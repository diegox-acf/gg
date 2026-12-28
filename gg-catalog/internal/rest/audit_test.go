package rest

import (
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"

	"github.com/stretchr/testify/require"

	"github.com/diegox-acf/gg-catalog/internal/catalog"
)

// The guards run before any handler, so these requests never reach the (nil) repository.
func TestAdminRoutesAreGuarded(t *testing.T) {
	router := NewRouter(slog.New(slog.DiscardHandler), catalog.NewService(nil, nil), nil, nil)

	routes := []struct {
		method, path string
		write        bool
	}{
		{http.MethodPost, "/v1/products", true},
		{http.MethodPut, "/v1/products/1", true},
		{http.MethodDelete, "/v1/products/1", true},
		{http.MethodPost, "/v1/products/1/images", true},
		{http.MethodDelete, "/v1/images/1", true},
		{http.MethodGet, "/admin/audit", false},
	}
	for _, rt := range routes {
		t.Run(rt.method+" "+rt.path, func(t *testing.T) {
			send := func(header http.Header) int {
				req := httptest.NewRequestWithContext(t.Context(), rt.method, rt.path, nil)
				req.Header = header
				rec := httptest.NewRecorder()
				router.ServeHTTP(rec, req)
				return rec.Code
			}
			require.Equal(t, http.StatusForbidden, send(http.Header{"X-User-Id": {"customer-1"}}))
			if rt.write {
				require.Equal(t, http.StatusBadRequest, send(http.Header{"X-User-Roles": {"admin"}}))
				require.Equal(t, http.StatusBadRequest, send(http.Header{"X-User-Roles": {"admin"}, "X-User-Id": {" "}}))
			}
		})
	}
}

func TestParseAuditFilter(t *testing.T) {
	cases := []struct {
		query string
		want  catalog.AuditFilter
		ok    bool
	}{
		{"", catalog.AuditFilter{Limit: 50}, true},
		{"before=7&limit=10", catalog.AuditFilter{Before: 7, Limit: 10}, true},
		{"limit=5000", catalog.AuditFilter{Limit: 100}, true},
		{"entity_type=product&entity_id=3", catalog.AuditFilter{EntityType: "product", EntityID: 3, Limit: 50}, true},
		{"entity_type=product", catalog.AuditFilter{}, false},
		{"entity_id=3", catalog.AuditFilter{}, false},
		{"entity_type=product&entity_id=x", catalog.AuditFilter{}, false},
		{"before=x", catalog.AuditFilter{}, false},
		{"before=0", catalog.AuditFilter{}, false},
		{"limit=0", catalog.AuditFilter{}, false},
	}
	for _, tc := range cases {
		t.Run(tc.query, func(t *testing.T) {
			q, err := url.ParseQuery(tc.query)
			require.NoError(t, err)
			got, err := parseAuditFilter(q)
			if !tc.ok {
				require.Error(t, err)
				return
			}
			require.NoError(t, err)
			require.Equal(t, tc.want, got)
		})
	}
}
