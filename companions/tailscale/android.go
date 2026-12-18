//go:build android

package main

import (
	"errors"
	"fmt"
	"maps"
	"net/http"
	"strings"

	"tailscale.com/ipn/localapi"
	"tailscale.com/net/netmon"
	"tailscale.com/tsweb"
)

// updateDefaultRouteInterface tells netmon which interface carries the
// default route. On Android this comes from the app's ConnectivityManager
// snapshot; a child process cannot discover it itself.
func updateDefaultRouteInterface(ifName string) {
	netmon.UpdateLastKnownDefaultRouteInterface(ifName)
}

// The upstream cert LocalAPI handler (ipn/localapi/cert.go) is excluded
// from Android builds, but Funnel's TLS listener fetches certificates
// through LocalClient.CertPair, which talks to that very handler. So on
// Android we register an equivalent "cert/" handler ourselves. It mirrors
// the upstream one: PermitWrite or PermitCert is required, the domain
// comes from /localapi/v0/cert/<domain>, and ?type=key|pair selects what
// PEM material is returned (pair is key first, then cert, matching what
// LocalClient.CertPair expects to parse).
func init() {
	localapi.Register("cert/", serveCert)
}

func serveCert(h *localapi.Handler, w http.ResponseWriter, r *http.Request) {
	if !h.PermitWrite && !h.PermitCert {
		http.Error(w, "cert access denied", http.StatusForbidden)
		return
	}
	domain, ok := strings.CutPrefix(r.URL.Path, "/localapi/v0/cert/")
	if !ok || domain == "" {
		http.Error(w, "internal handler config wired wrong", http.StatusInternalServerError)
		return
	}
	pair, err := h.LocalBackend().GetCertPEMWithValidity(r.Context(), domain, 0)
	if err != nil {
		var hs tsweb.HTTPStatuser
		if errors.As(err, &hs) {
			resp := hs.HTTPStatus()
			maps.Copy(w.Header(), resp.Header)
			code := resp.Code
			if code == 0 {
				code = http.StatusInternalServerError
			}
			http.Error(w, resp.Msg, code)
			return
		}
		http.Error(w, fmt.Sprint(err), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "text/plain")
	switch r.URL.Query().Get("type") {
	case "", "crt", "cert":
		_, _ = w.Write(pair.CertPEM)
	case "key":
		_, _ = w.Write(pair.KeyPEM)
	case "pair":
		_, _ = w.Write(pair.KeyPEM)
		_, _ = w.Write(pair.CertPEM)
	default:
		http.Error(w, `invalid type; want "cert" (default), "key", or "pair"`, http.StatusBadRequest)
	}
}
