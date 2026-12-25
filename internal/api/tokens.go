package api

import (
	"net/http"
	"strings"

	"github.com/anand34577/docveta/internal/auth"
)

// tokenRoutes lists the routes whose permission isn't the default one (see tokenScopes). The
// token needs any one of the scopes; an empty list means every token may use the route.
var tokenRoutes = map[string][]string{
	// Who am I, and which spaces can I upload to.
	"GET /api/v1/me": {},

	"POST /api/v1/documents":            {auth.ScopeUpload, auth.ScopeWrite},
	"OPTIONS /api/v1/uploads":           {auth.ScopeUpload, auth.ScopeWrite},
	"POST /api/v1/uploads":              {auth.ScopeUpload, auth.ScopeWrite},
	"HEAD /api/v1/uploads/{id}":         {auth.ScopeUpload, auth.ScopeWrite},
	"PATCH /api/v1/uploads/{id}":        {auth.ScopeUpload, auth.ScopeWrite},
	"DELETE /api/v1/uploads/{id}":       {auth.ScopeUpload, auth.ScopeWrite},
	"POST /api/v1/documents/search":     {auth.ScopeRead},
	"POST /api/v1/documents/archive":    {auth.ScopeRead},
	"POST /api/v1/ai/ask":               {auth.ScopeRead},
	"DELETE /api/v1/me/tokens/{id}":     {}, // its own; another one takes the account scope
	"GET /api/v1/notification-channels": {auth.ScopeAccount},
}

// tokenScopes says which permissions allow an API token to use a route. Everything is covered:
// a new route is closed to tokens without the matching permission unless it is listed above.
// Services still decide what the person behind the token may do.
func tokenScopes(pattern string) []string {
	if s, ok := tokenRoutes[pattern]; ok {
		return s
	}
	method, path, _ := strings.Cut(pattern, " ")
	switch {
	case strings.HasPrefix(path, "/api/v1/admin/"):
		return []string{auth.ScopeAdmin}
	case strings.HasPrefix(path, "/api/v1/me/"), path == "/api/v1/me", strings.HasPrefix(path, "/api/v1/notification-channels"):
		return []string{auth.ScopeAccount}
	case method == http.MethodGet || method == http.MethodHead:
		return []string{auth.ScopeRead}
	}
	return []string{auth.ScopeWrite}
}

func tokenAllowed(p *auth.Principal, r *http.Request) bool {
	scopes := tokenScopes(r.Pattern)
	if r.Pattern == "DELETE /api/v1/me/tokens/{id}" && r.PathValue("id") != p.TokenID.String() {
		return p.Has(auth.ScopeAccount)
	}
	if len(scopes) == 0 {
		return true
	}
	for _, s := range scopes {
		if p.Has(s) {
			return true
		}
	}
	return false
}
