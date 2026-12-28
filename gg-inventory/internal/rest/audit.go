package rest

import (
	"errors"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/diegox-acf/gg-inventory/internal/inventory"
)

const (
	userIDHeader    = "X-User-Id"
	userEmailHeader = "X-User-Email"

	defaultAuditLimit = 50
	maxAuditLimit     = 100
)

// RequireActor rejects an admin write that doesn't say who is making it: a change nobody can be
// named for must not happen (ADR-024). The BFF forwards the identity (ADR-022).
func RequireActor(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if actorFrom(r).ID == "" {
			writeError(w, http.StatusBadRequest, "missing required header: "+userIDHeader)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func actorFrom(r *http.Request) inventory.Actor {
	return inventory.Actor{
		ID:    strings.TrimSpace(r.Header.Get(userIDHeader)),
		Email: strings.TrimSpace(r.Header.Get(userEmailHeader)),
	}
}

// listAuditHandler serves the audit log newest first, paged by the ?before=<id> cursor.
func listAuditHandler(svc *inventory.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		filter, err := parseAuditFilter(r.URL.Query())
		if err != nil {
			writeError(w, http.StatusBadRequest, err.Error())
			return
		}
		page, err := svc.ListAudit(r.Context(), filter)
		if err != nil {
			writeError(w, http.StatusInternalServerError, "failed to list audit log")
			return
		}
		writeJSON(w, http.StatusOK, page)
	}
}

func parseAuditFilter(q url.Values) (inventory.AuditFilter, error) {
	f := inventory.AuditFilter{EntityType: q.Get("entity_type"), Limit: defaultAuditLimit}
	var err error
	if v := q.Get("before"); v != "" {
		if f.Before, err = strconv.ParseInt(v, 10, 64); err != nil || f.Before < 1 {
			return f, errors.New("invalid before")
		}
	}
	if v := q.Get("limit"); v != "" {
		if f.Limit, err = strconv.Atoi(v); err != nil || f.Limit < 1 {
			return f, errors.New("invalid limit")
		}
		f.Limit = min(f.Limit, maxAuditLimit)
	}
	if v := q.Get("entity_id"); v != "" {
		if f.EntityID, err = strconv.ParseInt(v, 10, 64); err != nil || f.EntityID < 1 {
			return f, errors.New("invalid entity_id")
		}
	}
	if (f.EntityType == "") != (f.EntityID == 0) {
		return f, errors.New("entity_type and entity_id must be given together")
	}
	return f, nil
}
