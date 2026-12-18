package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"

	"tailscale.com/ipn"
	"tailscale.com/net/netmon"
)

func TestInterfacesFromConfig(t *testing.T) {
	cfg := &netConfig{
		Ifaces: []ifaceConfig{
			{Name: "wlan0", Addrs: []string{"192.168.1.10/24", "fe80::1/64", "bogus"}},
			{Name: "lo", Addrs: []string{"127.0.0.1/8"}},
			{Name: "", Addrs: []string{"10.0.0.1/8"}},
		},
		Default: "wlan0",
	}
	ifaces := interfacesFromConfig(cfg)
	if len(ifaces) != 2 {
		t.Fatalf("got %d interfaces, want 2", len(ifaces))
	}
	var wlan netmon.Interface
	for _, ifc := range ifaces {
		if ifc.Name == "wlan0" {
			wlan = ifc
		}
	}
	if !wlan.IsUp() {
		t.Error("wlan0 should be up")
	}
	addrs, err := wlan.Addrs()
	if err != nil || len(addrs) != 2 {
		t.Fatalf("wlan0 addrs = %v, %v; want 2 addrs", addrs, err)
	}
	// Host address must be preserved, not masked to the network address.
	if got := addrs[0].String(); got != "192.168.1.10/24" {
		t.Errorf("first addr = %q, want 192.168.1.10/24", got)
	}
}

func TestDNSServers(t *testing.T) {
	applyNet(&netConfig{DNS: []string{"192.168.1.1", "223.5.5.5", "192.168.1.1", "  "}})
	got := dnsServers()
	want := []string{"192.168.1.1:53", "223.5.5.5:53", "1.1.1.1:53", "8.8.8.8:53"}
	if strings.Join(got, ",") != strings.Join(want, ",") {
		t.Errorf("dnsServers = %v, want %v", got, want)
	}
}

func TestStripCallerHeaders(t *testing.T) {
	h := http.Header{}
	h.Set("X-Eta-Tailscale", "spoofed")
	h.Set("X-Eta-Tailscale-Extra", "spoofed")
	h.Set("X-Eta-Caller", "spoofed")
	h.Set("Content-Type", "application/json")
	stripCallerHeaders(h)
	for k := range h {
		if strings.HasPrefix(strings.ToLower(k), "x-eta-") {
			t.Errorf("header %q was not stripped", k)
		}
	}
	if h.Get("Content-Type") != "application/json" {
		t.Error("unrelated header was stripped")
	}
}

func TestProxySetsAuthHeadersAndStripsSpoofed(t *testing.T) {
	var gotSecret, gotCaller, gotExtra string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotSecret = r.Header.Get("X-Eta-Tailscale")
		gotCaller = r.Header.Get("X-Eta-Caller")
		gotExtra = r.Header.Get("X-Eta-Tailscale-Extra")
		io.WriteString(w, "ok")
	}))
	defer upstream.Close()

	comp := &companion{
		upstream: strings.TrimPrefix(upstream.URL, "http://"),
		secret:   "s3cret",
	}
	front := httptest.NewServer(logRequests(comp.proxyHandler()))
	defer front.Close()

	req, _ := http.NewRequest(http.MethodPost, front.URL+"/mcp", strings.NewReader("{}"))
	req.Header.Set("X-Eta-Tailscale", "spoofed")
	req.Header.Set("X-Eta-Tailscale-Extra", "spoofed")
	req.Header.Set("X-Eta-Caller", "spoofed")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status = %d, want 200", resp.StatusCode)
	}
	if gotSecret != "s3cret" {
		t.Errorf("upstream X-Eta-Tailscale = %q, want the real secret", gotSecret)
	}
	if gotExtra != "" {
		t.Errorf("spoofed X-Eta-Tailscale-Extra reached upstream: %q", gotExtra)
	}
	if gotCaller == "" || gotCaller == "spoofed" {
		t.Errorf("upstream X-Eta-Caller = %q, want the real caller host", gotCaller)
	}
}

func TestConnContextExtractsFunnelSrc(t *testing.T) {
	client, server := net.Pipe()
	defer client.Close()
	defer server.Close()
	fc := &ipn.FunnelConn{Conn: server}
	fc.Src = netip.MustParseAddrPort("203.0.113.7:54321")
	ctx := connContext(context.Background(), fc)
	req := httptest.NewRequest(http.MethodGet, "https://eta.example.ts.net/mcp", nil)
	req = req.WithContext(ctx)
	req.RemoteAddr = "100.64.0.1:443"
	if got := callerAddr(req); got != "203.0.113.7:54321" {
		t.Errorf("callerAddr = %q, want Funnel src 203.0.113.7:54321", got)
	}
}
