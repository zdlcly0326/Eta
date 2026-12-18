// Command etats is a small companion process for the Eta Android app.
//
// It embeds Tailscale via tsnet, joins the user's tailnet, exposes a
// public HTTPS endpoint through Tailscale Funnel, and reverse-proxies
// requests to Eta's local MCP entry point. The app drives it over
// stdin/stdout with one JSON object per line; see README.md for the
// protocol.
package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/client/tailscale/apitype"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/ipn/localapi"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

// ---------------------------------------------------------------------------
// Protocol types
// ---------------------------------------------------------------------------

// netConfig is the network snapshot the app hands us over stdin. Android
// 11+ does not let a child process enumerate interfaces or read the DNS
// configuration, so the app (which can, via ConnectivityManager) passes
// what it sees.
type netConfig struct {
	Ifaces []ifaceConfig `json:"ifaces"`
	// Default is the name of the interface carrying the default route.
	Default string `json:"default"`
	// DNS holds DNS server addresses (plain IPs, optionally host:port).
	DNS []string `json:"dns"`
}

type ifaceConfig struct {
	Name  string   `json:"name"`
	Addrs []string `json:"addrs"` // CIDR notation, e.g. "192.168.1.10/24"
}

// stdinMessage is one line from the app.
type stdinMessage struct {
	Net    *netConfig `json:"net"`
	Logout bool       `json:"logout"`
}

// event is one line to the app on stdout.
type event struct {
	State   string `json:"state"`
	URL     string `json:"url,omitempty"`
	User    string `json:"user,omitempty"`
	Message string `json:"message,omitempty"`
}

var emitMu sync.Mutex

func emit(ev event) {
	emitMu.Lock()
	defer emitMu.Unlock()
	// os.Stdout writes are unbuffered; one Encode == one line.
	_ = json.NewEncoder(os.Stdout).Encode(ev)
}

func emitError(err error) {
	emit(event{State: "error", Message: err.Error()})
}

// ---------------------------------------------------------------------------
// Network state handed over by the app
// ---------------------------------------------------------------------------

var (
	curNet   atomic.Pointer[netConfig]
	netGen   atomic.Int64 // bumped on every accepted net update
	dnsRound atomic.Uint64
)

var fallbackDNS = []string{"223.5.5.5", "1.1.1.1", "8.8.8.8"}

// applyNet stores a fresh network snapshot and pushes the default-route
// interface name into netmon (Android build only; see android.go).
func applyNet(cfg *netConfig) {
	if cfg == nil {
		return
	}
	curNet.Store(cfg)
	netGen.Add(1)
	updateDefaultRouteInterface(cfg.Default)
}

// interfacesFromConfig converts the app's snapshot into netmon interfaces.
func interfacesFromConfig(cfg *netConfig) []netmon.Interface {
	if cfg == nil {
		return nil
	}
	out := make([]netmon.Interface, 0, len(cfg.Ifaces))
	for i, ic := range cfg.Ifaces {
		if ic.Name == "" {
			continue
		}
		flags := net.FlagUp | net.FlagBroadcast | net.FlagMulticast
		if ic.Name == "lo" {
			flags = net.FlagUp | net.FlagLoopback
		}
		iface := netmon.Interface{
			Interface: &net.Interface{
				Index: i + 1,
				MTU:   1500,
				Name:  ic.Name,
				Flags: flags,
			},
			AltAddrs: []net.Addr{},
		}
		for _, a := range ic.Addrs {
			if addr := parseAddr(a); addr != nil {
				iface.AltAddrs = append(iface.AltAddrs, addr)
			} else {
				log.Printf("etats: ignoring unparsable interface address %q", a)
			}
		}
		out = append(out, iface)
	}
	return out
}

// parseAddr parses "192.168.1.10/24" (or a bare IP) into a *net.IPNet
// that keeps the host address, not the masked network address.
func parseAddr(s string) net.Addr {
	s = strings.TrimSpace(s)
	if s == "" {
		return nil
	}
	if ip, ipnet, err := net.ParseCIDR(s); err == nil {
		return &net.IPNet{IP: ip, Mask: ipnet.Mask}
	}
	if ip := net.ParseIP(s); ip != nil {
		bits := 128
		if ip.To4() != nil {
			bits = 32
			ip = ip.To4()
		}
		return &net.IPNet{IP: ip, Mask: net.CIDRMask(bits, bits)}
	}
	return nil
}

// dnsServers returns the app-provided DNS servers followed by public
// fallbacks, de-duplicated, each as host:port.
func dnsServers() []string {
	var out []string
	seen := map[string]bool{}
	add := func(s string) {
		hp := normalizeDNSServer(s)
		if hp == "" || seen[hp] {
			return
		}
		seen[hp] = true
		out = append(out, hp)
	}
	if cfg := curNet.Load(); cfg != nil {
		for _, s := range cfg.DNS {
			add(s)
		}
	}
	for _, s := range fallbackDNS {
		add(s)
	}
	return out
}

func normalizeDNSServer(s string) string {
	s = strings.TrimSpace(s)
	if s == "" {
		return ""
	}
	if _, _, err := net.SplitHostPort(s); err == nil {
		return s // already host:port
	}
	return net.JoinHostPort(s, "53")
}

// installResolver makes Go's resolver dial the app-provided DNS servers
// (round-robin start, 3s per attempt) instead of reading resolv.conf,
// which Android child processes cannot do usefully.
func installResolver() {
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			servers := dnsServers()
			if len(servers) == 0 {
				return nil, errors.New("etats: no DNS servers available")
			}
			start := int(dnsRound.Add(1)-1) % len(servers)
			var lastErr error
			for i := 0; i < len(servers); i++ {
				server := servers[(start+i)%len(servers)]
				d := net.Dialer{Timeout: 3 * time.Second}
				conn, err := d.DialContext(ctx, network, server)
				if err == nil {
					return conn, nil
				}
				lastErr = err
				if ctx.Err() != nil {
					break
				}
			}
			return nil, lastErr
		},
	}
}

// ---------------------------------------------------------------------------
// eta-rebind LocalAPI handler
// ---------------------------------------------------------------------------

// registerRebindHandler exposes POST /localapi/v0/eta-rebind so that,
// after the app reports a network change, we can prod netmon and force
// magicsock to rebind its sockets onto the new network.
func registerRebindHandler() {
	localapi.Register("eta-rebind", func(h *localapi.Handler, w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		if !h.PermitWrite {
			http.Error(w, "rebind access denied", http.StatusForbidden)
			return
		}
		b := h.LocalBackend()
		if nm := b.NetMon(); nm != nil {
			nm.InjectEvent()
		}
		if err := b.DebugRebind(); err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})
}

// ---------------------------------------------------------------------------
// Companion
// ---------------------------------------------------------------------------

type companion struct {
	dir      string
	hostname string
	upstream string // host:port of Eta's local MCP entry
	secret   string

	lc atomic.Pointer[local.Client]

	loginMu   sync.Mutex
	lastLogin string
}

func (c *companion) emitLogin(url string) {
	if url == "" {
		return
	}
	c.loginMu.Lock()
	if url == c.lastLogin {
		c.loginMu.Unlock()
		return
	}
	c.lastLogin = url
	c.loginMu.Unlock()
	emit(event{State: "login", URL: url})
}

// triggerRebind asks the backend (via our eta-rebind LocalAPI handler) to
// pick up the new network. It waits briefly for the LocalClient to exist
// if a net update races startup.
func (c *companion) triggerRebind(ctx context.Context) {
	go func() {
		deadline := time.Now().Add(30 * time.Second)
		for {
			if lc := c.lc.Load(); lc != nil {
				reqCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
				req, err := http.NewRequestWithContext(reqCtx, http.MethodPost,
					"http://"+apitype.LocalAPIHost+"/localapi/v0/eta-rebind", nil)
				if err == nil {
					resp, err := lc.DoLocalRequest(req)
					if err != nil {
						log.Printf("etats: eta-rebind request failed: %v", err)
					} else {
						io.Copy(io.Discard, resp.Body)
						resp.Body.Close()
						if resp.StatusCode != http.StatusNoContent {
							log.Printf("etats: eta-rebind returned %s", resp.Status)
						}
					}
				}
				cancel()
				return
			}
			if time.Now().After(deadline) || ctx.Err() != nil {
				return
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(500 * time.Millisecond):
			}
		}
	}()
}

// run is the tsnet lifecycle: start, watch for the login URL, wait until
// the node is up, open the Funnel listener (retrying while Funnel is not
// yet enabled), prefetch the TLS certificate, then serve the reverse
// proxy until ctx is cancelled.
func (c *companion) run(ctx context.Context) error {
	srv := &tsnet.Server{
		Hostname: c.hostname,
		Dir:      c.dir,
		// Keep stderr for our own milestone lines. The login URL is
		// delivered to the app as a "login" event; don't duplicate it
		// (or tsnet's verbose backend log) into stderr.
		UserLogf: func(string, ...any) {},
		Logf:     func(string, ...any) {},
	}
	defer srv.Close()

	lc, err := srv.LocalClient() // starts the backend
	if err != nil {
		return fmt.Errorf("starting tsnet: %w", err)
	}
	c.lc.Store(lc)
	if netGen.Load() > 1 {
		// A net update raced startup and found no LocalClient yet.
		c.triggerRebind(ctx)
	}

	// Watch the IPN bus for the interactive login URL.
	if watcher, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState); err != nil {
		log.Printf("etats: WatchIPNBus failed (falling back to status polling): %v", err)
	} else {
		defer watcher.Close()
		go func() {
			for {
				n, err := watcher.Next()
				if err != nil {
					return
				}
				if n.BrowseToURL != nil {
					c.emitLogin(*n.BrowseToURL)
				}
				if n.ErrMessage != nil && *n.ErrMessage != "" {
					log.Printf("etats: backend error: %s", *n.ErrMessage)
				}
			}
		}()
	}

	// Belt and braces: poll status for AuthURL while Up blocks, in case
	// the bus watch missed it.
	upDone := make(chan struct{})
	go func() {
		ticker := time.NewTicker(2 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-upDone:
				return
			case <-ctx.Done():
				return
			case <-ticker.C:
				pollCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
				if st, err := lc.StatusWithoutPeers(pollCtx); err == nil && st != nil {
					c.emitLogin(st.AuthURL)
				}
				cancel()
			}
		}
	}()

	log.Printf("etats: joining tailnet as %q", c.hostname)
	status, err := srv.Up(ctx)
	close(upDone)
	if err != nil {
		return fmt.Errorf("joining tailnet: %w", err)
	}
	domain := certDomain(status)
	user := loginName(status)
	log.Printf("etats: node is up (domain=%s)", domain)

	// Open the public Funnel listener, retrying every 5s while Funnel
	// (or HTTPS) is not yet enabled on the tailnet.
	var ln net.Listener
	lastFunnelURL := ""
	for {
		ln, err = srv.ListenFunnel("tcp", ":443")
		if err == nil {
			break
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		log.Printf("etats: ListenFunnel not ready yet: %v", err)
		qCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
		resp, qerr := lc.QueryFeature(qCtx, "funnel")
		cancel()
		if qerr != nil {
			log.Printf("etats: QueryFeature(funnel) failed: %v", qerr)
		} else if resp != nil && resp.URL != "" && resp.URL != lastFunnelURL {
			lastFunnelURL = resp.URL
			emit(event{State: "funnel", URL: resp.URL, User: user})
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(5 * time.Second):
		}
		// Refresh status: the domain/user may only appear once the
		// feature is enabled.
		if st, serr := lc.StatusWithoutPeers(ctx); serr == nil && st != nil {
			if d := certDomain(st); d != "" {
				domain = d
			}
			if u := loginName(st); u != "" {
				user = u
			}
		}
	}
	defer ln.Close()
	if domain == "" {
		if st, serr := lc.StatusWithoutPeers(ctx); serr == nil && st != nil {
			domain = certDomain(st)
			if u := loginName(st); u != "" {
				user = u
			}
		}
	}
	if domain == "" {
		return errors.New("no certificate domain available for this node; HTTPS may not be enabled on the tailnet")
	}

	// Prefetch the TLS certificate before declaring readiness so the
	// first public request does not stall on ACME issuance. Each round
	// waits at most two minutes.
	for {
		certCtx, cancel := context.WithTimeout(ctx, 2*time.Minute)
		_, _, err = lc.CertPair(certCtx, domain)
		cancel()
		if err == nil {
			break
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		log.Printf("etats: certificate prefetch failed, retrying: %v", err)
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(5 * time.Second):
		}
	}

	emit(event{State: "ready", URL: "https://" + domain, User: user})
	log.Printf("etats: ready at https://%s, proxying to %s", domain, c.upstream)

	httpSrv := &http.Server{
		Handler:           logRequests(c.proxyHandler()),
		ConnContext:       connContext,
		ReadHeaderTimeout: time.Minute,
	}
	go func() {
		<-ctx.Done()
		_ = httpSrv.Close()
	}()
	if err := httpSrv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return fmt.Errorf("serving funnel listener: %w", err)
	}
	return nil
}

func certDomain(st *ipnstate.Status) string {
	if st == nil {
		return ""
	}
	if len(st.CertDomains) > 0 {
		return st.CertDomains[0]
	}
	if st.Self != nil {
		return strings.TrimSuffix(st.Self.DNSName, ".")
	}
	return ""
}

func loginName(st *ipnstate.Status) string {
	if st == nil || st.Self == nil {
		return ""
	}
	if prof, ok := st.User[st.Self.UserID]; ok {
		if prof.LoginName != "" {
			return prof.LoginName
		}
		return prof.DisplayName
	}
	return ""
}

// logout logs the node out of the tailnet (best effort, 15s cap).
func (c *companion) logout(ctx context.Context) {
	lc := c.lc.Load()
	if lc == nil {
		return
	}
	logoutCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 15*time.Second)
	defer cancel()
	if err := lc.Logout(logoutCtx); err != nil {
		log.Printf("etats: logout failed: %v", err)
	}
}

// ---------------------------------------------------------------------------
// Reverse proxy
// ---------------------------------------------------------------------------

type callerAddrKey struct{}

// connContext records the real caller address for Funnel connections.
// ListenFunnel wraps the listener in TLS, so unwrap to find the
// *ipn.FunnelConn underneath.
func connContext(ctx context.Context, conn net.Conn) context.Context {
	for conn != nil {
		if fc, ok := conn.(*ipn.FunnelConn); ok {
			return context.WithValue(ctx, callerAddrKey{}, fc.Src.String())
		}
		if tc, ok := conn.(*tls.Conn); ok {
			conn = tc.NetConn()
			continue
		}
		if uw, ok := conn.(interface{ NetConn() net.Conn }); ok {
			conn = uw.NetConn()
			continue
		}
		break
	}
	return ctx
}

func callerAddr(r *http.Request) string {
	if v, ok := r.Context().Value(callerAddrKey{}).(string); ok && v != "" {
		return v
	}
	if host, _, err := net.SplitHostPort(r.RemoteAddr); err == nil {
		return host
	}
	return r.RemoteAddr
}

// stripCallerHeaders removes any caller-supplied X-Eta-Tailscale* /
// X-Eta-Caller* headers so they cannot spoof the ones we set ourselves.
func stripCallerHeaders(h http.Header) {
	for k := range h {
		lk := strings.ToLower(k)
		if strings.HasPrefix(lk, "x-eta-tailscale") || strings.HasPrefix(lk, "x-eta-caller") {
			delete(h, k)
		}
	}
}

func (c *companion) proxyHandler() http.Handler {
	target := &url.URL{Scheme: "http", Host: c.upstream}
	proxy := &httputil.ReverseProxy{
		Rewrite: func(pr *httputil.ProxyRequest) {
			pr.SetURL(target)
			stripCallerHeaders(pr.Out.Header)
			pr.Out.Header.Set("X-Eta-Tailscale", c.secret)
			pr.Out.Header.Set("X-Eta-Caller", callerAddr(pr.In))
		},
		// Stream responses (SSE / MCP streaming) without buffering.
		FlushInterval: -1,
		Transport: &http.Transport{
			Proxy: nil, // upstream is on-device; never use an env proxy
			DialContext: (&net.Dialer{
				Timeout: 10 * time.Second,
			}).DialContext,
			MaxIdleConns:        16,
			IdleConnTimeout:     90 * time.Second,
			TLSHandshakeTimeout: 10 * time.Second,
			// No ResponseHeaderTimeout: MCP streams may idle.
		},
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			log.Printf("etats: proxy error for %s %s: %v", r.Method, r.URL.Path, err)
			http.Error(w, "bad gateway", http.StatusBadGateway)
		},
	}
	return proxy
}

// statusRecorder captures the response status while preserving the
// optional interfaces ReverseProxy needs (Flusher for streaming,
// Hijacker for protocol upgrades) via Unwrap + explicit delegation.
type statusRecorder struct {
	http.ResponseWriter
	status      int
	wroteHeader bool
}

func (r *statusRecorder) WriteHeader(code int) {
	if !r.wroteHeader {
		r.status = code
		r.wroteHeader = true
	}
	r.ResponseWriter.WriteHeader(code)
}

func (r *statusRecorder) Write(b []byte) (int, error) {
	if !r.wroteHeader {
		r.WriteHeader(http.StatusOK)
	}
	return r.ResponseWriter.Write(b)
}

func (r *statusRecorder) Flush() {
	if !r.wroteHeader {
		r.WriteHeader(http.StatusOK)
	}
	if f, ok := r.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func (r *statusRecorder) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	if h, ok := r.ResponseWriter.(http.Hijacker); ok {
		return h.Hijack()
	}
	return nil, nil, errors.New("hijacking not supported")
}

func (r *statusRecorder) Unwrap() http.ResponseWriter { return r.ResponseWriter }

// logRequests logs method, path (never the query string), status and
// duration to stderr. Headers and bodies are never logged.
func logRequests(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		rec := &statusRecorder{ResponseWriter: w, status: http.StatusOK}
		next.ServeHTTP(rec, r)
		log.Printf("etats: %s %s %d %s", r.Method, r.URL.Path, rec.status,
			time.Since(start).Round(time.Millisecond))
	})
}

// ---------------------------------------------------------------------------
// main
// ---------------------------------------------------------------------------

func main() {
	log.SetOutput(os.Stderr)
	log.SetFlags(log.LstdFlags)
	os.Exit(realMain())
}

func realMain() int {
	// Android's CA store lives outside the paths Go probes by default.
	if runtime.GOOS == "android" && os.Getenv("SSL_CERT_DIR") == "" {
		_ = os.Setenv("SSL_CERT_DIR",
			"/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts")
	}

	dir := os.Getenv("ETA_TS_DIR")
	upstream := os.Getenv("ETA_TS_UPSTREAM")
	secret := os.Getenv("ETA_TS_SECRET")
	hostname := os.Getenv("ETA_TS_HOSTNAME")
	if hostname == "" {
		hostname = "eta"
	}
	switch {
	case dir == "":
		emitError(errors.New("ETA_TS_DIR is not set"))
		return 2
	case upstream == "":
		emitError(errors.New("ETA_TS_UPSTREAM is not set"))
		return 2
	case secret == "":
		emitError(errors.New("ETA_TS_SECRET is not set"))
		return 2
	}
	if _, _, err := net.SplitHostPort(upstream); err != nil {
		emitError(fmt.Errorf("ETA_TS_UPSTREAM %q is not host:port: %w", upstream, err))
		return 2
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		emitError(fmt.Errorf("creating ETA_TS_DIR: %w", err))
		return 2
	}
	// Keep tsnet state private even if the dir already existed.
	_ = os.Chmod(dir, 0o700)

	installResolver()
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		return interfacesFromConfig(curNet.Load()), nil
	})
	registerRebindHandler()

	comp := &companion{dir: dir, hostname: hostname, upstream: upstream, secret: secret}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	msgs := make(chan stdinMessage)
	stdinDone := make(chan struct{})
	go readStdin(msgs, stdinDone)

	// The first line must carry the network snapshot; tsnet cannot do
	// anything useful on Android before we know the interfaces/DNS.
	var firstNet *netConfig
waitFirst:
	for {
		select {
		case msg := <-msgs:
			switch {
			case msg.Logout:
				emit(event{State: "loggedOut"})
				return 0
			case msg.Net != nil:
				firstNet = msg.Net
				break waitFirst
			default:
				log.Printf("etats: ignoring stdin line without net/logout before first net")
			}
		case <-stdinDone:
			emitError(errors.New("stdin closed before the first network snapshot"))
			return 1
		}
	}
	applyNet(firstNet)

	runErr := make(chan error, 1)
	go func() { runErr <- comp.run(ctx) }()

	for {
		select {
		case msg := <-msgs:
			switch {
			case msg.Logout:
				comp.logout(ctx)
				emit(event{State: "loggedOut"})
				cancel()
				return 0
			case msg.Net != nil:
				applyNet(msg.Net)
				comp.triggerRebind(ctx)
			default:
				log.Printf("etats: ignoring unrecognized stdin line")
			}
		case <-stdinDone:
			log.Printf("etats: stdin closed, exiting")
			cancel()
			return 0
		case err := <-runErr:
			if err != nil && ctx.Err() == nil {
				emitError(err)
				return 1
			}
			return 0
		}
	}
}

// readStdin parses one JSON object per line until EOF. Blank lines are
// skipped; malformed lines are logged and skipped.
func readStdin(msgs chan<- stdinMessage, done chan<- struct{}) {
	defer close(done)
	reader := bufio.NewReader(os.Stdin)
	for {
		line, err := reader.ReadString('\n')
		if trimmed := strings.TrimSpace(line); trimmed != "" {
			var msg stdinMessage
			if jerr := json.Unmarshal([]byte(trimmed), &msg); jerr != nil {
				log.Printf("etats: ignoring malformed stdin line: %v", jerr)
			} else {
				msgs <- msg
			}
		}
		if err != nil {
			return
		}
	}
}
