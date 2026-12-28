package rest

import (
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"

	"github.com/stretchr/testify/require"

	"github.com/diegox-acf/gg-inventory/internal/inventory"
)

// The guards run before any handler, so these requests never reach the (nil) repository.
func TestAdminRoutesAreGuarded(t *testing.T) {
	router := NewRouter(slog.New(slog.DiscardHandler), inventory.NewService(nil))
	send := func(method, path string, header http.Header) int {
		req := httptest.NewRequestWithContext(t.Context(), method, path, nil)
		req.Header = header
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		return rec.Code
	}

	noRole := http.Header{"X-User-Id": {"customer-1"}}
	require.Equal(t, http.StatusForbidden, send(http.MethodGet, "/admin/audit", noRole))
	require.Equal(t, http.StatusForbidden, send(http.MethodPost, "/admin/stock/1/restock", noRole))

	noActor := http.Header{"X-User-Roles": {"admin"}}
	require.Equal(t, http.StatusBadRequest, send(http.MethodPost, "/admin/stock/1/restock", noActor))
}

func TestParseAuditFilter(t *testing.T) {
	cases := []struct {
		query string
		want  inventory.AuditFilter
		ok    bool
	}{
		{"", inventory.AuditFilter{Limit: 50}, true},
		{"before=7&limit=10", inventory.AuditFilter{Before: 7, Limit: 10}, true},
		{"limit=5000", inventory.AuditFilter{Limit: 100}, true},
		{"entity_type=stock&entity_id=3", inventory.AuditFilter{EntityType: "stock", EntityID: 3, Limit: 50}, true},
		{"entity_type=stock", inventory.AuditFilter{}, false},
		{"entity_id=3", inventory.AuditFilter{}, false},
		{"entity_type=stock&entity_id=x", inventory.AuditFilter{}, false},
		{"before=x", inventory.AuditFilter{}, false},
		{"before=0", inventory.AuditFilter{}, false},
		{"limit=0", inventory.AuditFilter{}, false},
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
