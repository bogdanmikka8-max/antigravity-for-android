package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestWebdeskGuardAndPageV37(t *testing.T) {
	oldTok := *tok
	*tok = "test-secret-token"
	defer func() { *tok = oldTok }()

	h := guard(pageHandler)

	// Missing token must return 401.
	req401 := httptest.NewRequest("GET", "/", nil)
	rec401 := httptest.NewRecorder()
	h(rec401, req401)
	if rec401.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", rec401.Code)
	}

	// Valid token serves webdesk 2.0 HTML with HiDPI, Ctrl+C (\x03), and resize.
	req200 := httptest.NewRequest("GET", "/?token=test-secret-token", nil)
	rec200 := httptest.NewRecorder()
	h(rec200, req200)
	if rec200.Code != http.StatusOK {
		t.Fatalf("expected 200 with valid token, got %d", rec200.Code)
	}
	body := rec200.Body.String()
	for _, needle := range []string{"webdesk 2.0", "devicePixelRatio", "sendRaw('\\x03')", "sendResize"} {
		if !strings.Contains(body, needle) {
			t.Fatalf("webdesk HTML missing expected feature %q", needle)
		}
	}
}
