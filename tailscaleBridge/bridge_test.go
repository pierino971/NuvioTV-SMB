package tsbridge

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"tailscale.com/tsnet"
)

func TestEnsureWritableEnvDirsSetsMissingVars(t *testing.T) {
	tempBase := t.TempDir()
	keys := []string{"TS_LOGS_DIR", "HOME", "XDG_CACHE_HOME", "XDG_CONFIG_HOME", "TMPDIR"}
	for _, key := range keys {
		t.Setenv(key, "")
	}

	ensureWritableEnvDirs(tempBase)

	for _, key := range keys {
		val := strings.TrimSpace(os.Getenv(key))
		if val == "" {
			t.Fatalf("expected env %s to be populated", key)
		}
		if !strings.HasPrefix(val, tempBase) {
			t.Fatalf("expected env %s=%q to live under %q", key, val, tempBase)
		}
		if !isWritableDir(val) {
			t.Fatalf("expected env %s=%q to be writable", key, val)
		}
	}
}

func TestWithRecoveryReturnsJson500InsteadOfDroppingStream(t *testing.T) {
	b := &Bridge{token: "testtoken123456"}
	handler := b.withRecovery(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		panic("simulated logpolicy.LogsDir failure")
	}))

	req := httptest.NewRequest(http.MethodPost, "/v1/start", bytes.NewBufferString("{}"))
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	if rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 status, got %d", rec.Code)
	}
	var payload map[string]string
	if err := json.Unmarshal(rec.Body.Bytes(), &payload); err != nil {
		t.Fatalf("expected valid JSON body, got %q (%v)", rec.Body.String(), err)
	}
	if !strings.Contains(payload["error"], "simulated logpolicy.LogsDir failure") {
		t.Fatalf("expected panic message in JSON error, got %q", payload["error"])
	}
}

func TestStartBridgeSetsEnvDirsAndRespondsToStatus(t *testing.T) {
	base := filepath.Join(t.TempDir(), "bridge")
	b, err := StartBridge(base)
	if err != nil {
		t.Fatalf("StartBridge failed: %v", err)
	}
	defer b.Close()

	req, err := http.NewRequest(http.MethodGet, "http://127.0.0.1:"+strconv.Itoa(b.ControlPort())+"/v1/status", nil)
	if err != nil {
		t.Fatalf("NewRequest: %v", err)
	}
	req.Header.Set("X-Nuvio-Bridge-Token", b.Token())
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("status request failed: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 status, got %d", resp.StatusCode)
	}
}

func TestStartServerSafelyRecoversPanicAndLogsStack(t *testing.T) {
	b := &Bridge{}
	var nilSrv *tsnet.Server
	err := b.startServerSafely(nilSrv)
	if err == nil {
		t.Fatalf("expected panic to be converted into non-nil error")
	}
	if !strings.Contains(err.Error(), "tailscale panic:") {
		t.Fatalf("expected panic prefix in error, got %v", err)
	}
	if len(b.snapshotLogs()) == 0 {
		t.Fatalf("expected panic stack trace to be captured in bridge logs")
	}
}

func TestResolveTailscalePeerIPAndTargetMatching(t *testing.T) {
	b := &Bridge{}
	peers := []PeerInfo{
		{HostName: "Home Server", DNSName: "home-server.tail123.ts.net.", TailscaleIP: "100.64.0.10", Online: false},
		{HostName: "Home Server", DNSName: "home-server.tail123.ts.net.", TailscaleIP: "100.64.0.20", Online: true},
	}

	if got := normalizeTailscalePeerName("  Home_Server.local. "); got != "home-server" {
		t.Fatalf("expected normalized name home-server, got %q", got)
	}
	for _, query := range []string{"home-server", "Home Server", "home_server.local", "HOME-SERVER.LOCAL.", "home-server.tail123.ts.net"} {
		if !b.isTailscaleTarget(query, peers) {
			t.Fatalf("expected %q to match tailscale target", query)
		}
		if got := resolveTailscalePeerIP(query, peers); got != "100.64.0.20" {
			t.Fatalf("expected %q to resolve to 100.64.0.20, got %q", query, got)
		}
	}
	if got := b.resolveAddressWithPeers("Home Server:445", peers); got != "100.64.0.20:445" {
		t.Fatalf("expected resolved address 100.64.0.20:445, got %q", got)
	}
	if b.isTailscaleTarget("192.168.1.50", peers) {
		t.Fatalf("expected LAN IP not to match tailscale target")
	}
}
