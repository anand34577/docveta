package app

import (
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/anand34577/docveta/internal/jobs"
)

// More edits at once than there are database connections must all finish: a role check on a
// second connection inside the edit's transaction used to freeze the whole server.
func TestManyEditsAtOnce(t *testing.T) {
	e := newEnv(t)
	doc := e.c.upload(e.family, "a.txt", []byte("many hands"))
	e.c.waitStatus(doc.ID, "ready")
	n := int(e.a.Pool.Config().MaxConns) * 5
	codes := make([]int, n)
	h := &http.Client{Jar: e.c.h.Jar, Timeout: 30 * time.Second}
	var wg sync.WaitGroup
	for i := range n {
		wg.Add(1)
		go func() {
			defer wg.Done()
			method, path, body := "PATCH", "/api/v1/documents/"+doc.ID, fmt.Sprintf(`{"title":"Edit %d"}`, i)
			if i%3 == 0 {
				method, path, body = "POST", path+"/notes", `{"body":"a note"}`
			}
			req, _ := http.NewRequest(method, e.srv.URL+path, strings.NewReader(body))
			res, err := h.Do(req)
			if err != nil {
				return
			}
			res.Body.Close()
			codes[i] = res.StatusCode
		}()
	}
	wg.Wait()
	for i, c := range codes {
		if c != 200 && c != 201 {
			t.Fatalf("request %d of %d: status %d (0: it never answered)", i, n, c)
		}
	}
}

// Every route that a signed-in person can use refuses a token without the matching permission.
func TestTokenPermissions(t *testing.T) {
	e := newEnv(t)
	c := e.c
	doc := c.upload(e.family, "secret-title.txt", []byte("private words"))
	c.waitStatus(doc.ID, "ready")
	token := func(name string, scopes ...string) (*client, string) {
		var r struct {
			Secret string `json:"secret"`
			Token  struct {
				ID     string   `json:"id"`
				Scopes []string `json:"scopes"`
			} `json:"token"`
		}
		c.do("POST", "/api/v1/me/tokens", map[string]any{"name": name, "scopes": scopes}, 201, &r)
		tc := newClient(t, e.srv.URL)
		tc.token = r.Secret
		return tc, r.Token.ID
	}
	up, upID := token("uploader", "upload")
	ro, _ := token("reader", "documents:read")
	acc, _ := token("account", "account")
	app, appID := token("Docveta Android (Pixel)", "documents:read", "documents:write", "upload")

	for _, p := range []string{"/documents/suggest?q=secret", "/documents/stats", "/documents", "/spaces", "/users/directory", "/me/sessions",
		"/me/tokens", "/tags", "/saved-views", "/collections", "/notifications", "/notification-channels", "/me/2fa"} {
		up.do("GET", "/api/v1"+p, nil, 403, nil)
	}
	up.do("GET", "/api/v1/me", nil, 200, nil) // which spaces it can upload to
	for _, x := range []struct{ method, path string }{{"PATCH", "/me"}, {"DELETE", "/me/sessions/others"}, {"DELETE", "/me/tokens/" + upID},
		{"PUT", "/me/notification-prefs"}, {"POST", "/collections"}, {"POST", "/saved-views"}, {"POST", "/notifications/read"}, {"DELETE", "/trash"}} {
		ro.do(x.method, "/api/v1"+x.path, map[string]any{}, 403, nil)
	}
	ro.do("GET", "/api/v1/documents/suggest?q=secret", nil, 200, nil)
	acc.do("GET", "/api/v1/documents", nil, 403, nil)
	acc.do("PATCH", "/api/v1/me", map[string]any{"display_name": "Admin User"}, 200, nil)
	up.do("DELETE", "/api/v1/me/tokens/"+upID, nil, 204, nil) // a token can always end itself
	// The Android app keeps managing the account, and can sign itself out.
	app.do("GET", "/api/v1/me/sessions", nil, 200, nil)
	app.do("PATCH", "/api/v1/me", map[string]any{"display_name": "Admin User"}, 200, nil)
	app.do("DELETE", "/api/v1/me/tokens/"+appID, nil, 204, nil)
}

// A scheduled workflow reaches every matching document, not only the newest 500.
func TestScheduleReachesEveryDocument(t *testing.T) {
	e := newEnv(t)
	var wf struct{ ID string }
	e.c.do("POST", "/api/v1/workflows", map[string]any{"space_id": e.family, "name": "Nightly", "trigger": "schedule", "schedule_time": "00:00",
		"actions": []map[string]any{{"type": "add_tags", "names": []string{"Nightly"}}}}, 201, &wf)
	if _, err := e.a.Pool.Exec(e.ctx, `INSERT INTO documents (id, space_id, title, language, content_hash, mime_type, size_bytes, original_filename, source, status, added_at)
		SELECT gen_random_uuid(), $1, 'd'||g, 'en', sha256(g::text::bytea), 'text/plain', 1, 'x', 'api', 'ready', now()-make_interval(mins=>g) FROM generate_series(1,620) g`, e.family); err != nil {
		t.Fatal(err)
	}
	if err := e.a.Workflows.RunScheduled(e.ctx, time.Now()); err != nil {
		t.Fatal(err)
	}
	var n int
	if err := e.a.Pool.QueryRow(e.ctx, `SELECT count(DISTINCT document_id) FROM workflow_runs WHERE workflow_id=$1`, wf.ID).Scan(&n); err != nil || n != 620 {
		t.Fatalf("handled %d of 620, %v", n, err)
	}
}

// The same file sent several times at once becomes one document.
func TestSameFileAtOnce(t *testing.T) {
	e := newEnv(t)
	var wg sync.WaitGroup
	codes := make([]int, 6)
	for i := range codes {
		wg.Add(1)
		go func() {
			defer wg.Done()
			var b strings.Builder
			mw := newMultipart(&b)
			_ = mw.WriteField("space_id", e.family)
			f, _ := mw.CreateFormFile("file", "same.txt")
			_, _ = f.Write([]byte("sent by an impatient double click"))
			mw.Close()
			req, _ := http.NewRequest("POST", e.srv.URL+"/api/v1/documents", strings.NewReader(b.String()))
			req.Header.Set("Content-Type", mw.FormDataContentType())
			if res, err := e.c.h.Do(req); err == nil {
				res.Body.Close()
				codes[i] = res.StatusCode
			}
		}()
	}
	wg.Wait()
	created := 0
	for _, c := range codes {
		if c == 201 {
			created++
		} else if c != 409 {
			t.Errorf("status %d, want 201 or 409", c)
		}
	}
	if created != 1 {
		t.Errorf("%d copies created: %v", created, codes)
	}
}

func TestPermanentDeletionIsAudited(t *testing.T) {
	e := newEnv(t)
	c := e.c
	var me struct {
		Spaces []struct{ ID, Kind string } `json:"spaces"`
	}
	c.do("GET", "/api/v1/me", nil, 200, &me)
	personal := me.Spaces[0].ID
	if me.Spaces[0].Kind != "personal" {
		personal = me.Spaces[1].ID
	}
	shared := c.upload(e.family, "Rental agreement.txt", []byte("shared paper"))
	private := c.upload(personal, "Diary.txt", []byte("private paper"))
	expired := c.upload(e.family, "Old receipt.txt", []byte("old paper"))
	for _, d := range []string{shared.ID, private.ID, expired.ID} {
		c.waitStatus(d, "ready")
		c.do("DELETE", "/api/v1/documents/"+d, nil, 204, nil)
	}
	c.do("DELETE", "/api/v1/documents/"+shared.ID+"?permanent=true", nil, 204, nil)
	c.do("DELETE", "/api/v1/documents/"+private.ID+"?permanent=true", nil, 204, nil)
	if n, err := e.a.Documents.PurgeExpired(e.ctx, time.Now().Add(time.Minute)); err != nil || n != 1 {
		t.Fatalf("purged %d, %v", n, err)
	}
	var log struct {
		Items []struct {
			TargetID  string         `json:"target_id"`
			ActorType string         `json:"actor_type"`
			ActorName string         `json:"actor_name"`
			Details   map[string]any `json:"details"`
		} `json:"items"`
	}
	c.do("GET", "/api/v1/admin/audit?action=document.delete", nil, 200, &log)
	if len(log.Items) != 3 {
		t.Fatalf("%d entries, want 3: %+v", len(log.Items), log.Items)
	}
	for _, x := range log.Items {
		switch x.TargetID {
		case shared.ID:
			if x.ActorName != "Admin User" || x.Details["title"] != "Rental agreement" || x.Details["space"] != "Family" {
				t.Errorf("shared: %+v", x)
			}
		case private.ID: // administrators read this log: no titles from someone's personal space
			if _, ok := x.Details["title"]; ok {
				t.Errorf("the title of a personal document is in the audit log: %+v", x)
			}
		case expired.ID:
			if x.ActorType != "system" || x.Details["trash_expired"] != true {
				t.Errorf("expired: %+v", x)
			}
		}
	}
}

// Input nobody should send is refused as such, not as a server error.
func TestBadInputIsRefused(t *testing.T) {
	e := newEnv(t)
	c := e.c
	a, b := c.upload(e.family, "a.txt", []byte("one")), c.upload(e.family, "b.txt", []byte("two"))
	c.waitStatus(a.ID, "ready")
	c.waitStatus(b.ID, "ready")
	for _, p := range []string{"date_from=notadate", "date_to=2026-13-45", "date_from=0000-01-01"} {
		c.do("GET", "/api/v1/documents?"+p, nil, 422, nil)
	}
	c.do("PATCH", "/api/v1/documents/"+a.ID, map[string]any{"document_date": "0000-01-01"}, 422, nil)
	c.do("PATCH", "/api/v1/documents/"+a.ID, map[string]any{"title": "nul \x00 here"}, 422, nil)
	c.do("POST", "/api/v1/saved-views", map[string]any{"name": "bad", "query": map[string]any{"date_from": "zz"}}, 422, nil)
	c.do("POST", "/api/v1/spaces", map[string]any{"name": "x", "color": "javascript:"}, 422, nil)
	c.do("POST", "/api/v1/spaces", map[string]any{"name": "x", "default_language": strings.Repeat("e", 40)}, 422, nil)

	// The message says what is wrong.
	var p struct{ Title string }
	_ = json.Unmarshal(c.raw("PATCH", "/api/v1/documents/"+a.ID, strings.NewReader(`{"title":" "}`), map[string]string{"Content-Type": "application/json"}, 422), &p)
	if p.Title != "Title can't be empty" {
		t.Errorf("message: %q", p.Title)
	}

	// The highest archive number there is must not stop everyone from getting the next one.
	c.do("PATCH", "/api/v1/documents/"+a.ID, map[string]any{"asn": int64(9223372036854775807)}, 422, nil)
	c.do("PATCH", "/api/v1/documents/"+a.ID, map[string]any{"asn": int64(999_999_999_999_999)}, 200, nil)
	var d struct{ ASN int64 }
	c.do("POST", "/api/v1/documents/"+b.ID+"/asn", nil, 201, &d)
	if d.ASN != 1 {
		t.Errorf("next number %d, want 1", d.ASN)
	}
}

// Text saved by older or other programs is accepted, searchable, and shown as it was written;
// the download stays the original.
func TestTextInOtherEncodings(t *testing.T) {
	e := newEnv(t)
	utf16 := []byte{0xFF, 0xFE}
	for _, r := range "Mietvertrag für Büro" {
		utf16 = append(utf16, byte(r), byte(r>>8))
	}
	for name, x := range map[string]struct {
		b    []byte
		want string
	}{
		"utf16.txt":   {utf16, "Mietvertrag für Büro"},
		"cp1252.txt":  {[]byte("Caf\xe9 receipt \x80 12"), "Café receipt € 12"},
		"utf8bom.txt": {[]byte("\xef\xbb\xbfplain bill"), "plain bill"},
	} {
		d := e.c.upload(e.family, name, x.b)
		e.c.waitStatus(d.ID, "ready")
		if got := string(e.c.raw("GET", "/api/v1/documents/"+d.ID+"/file", nil, nil, 200)); got != x.want {
			t.Errorf("%s shown as %q", name, got)
		}
		if got := e.c.raw("GET", "/api/v1/documents/"+d.ID+"/file?download=1", nil, nil, 200); string(got) != string(x.b) {
			t.Errorf("%s: the download was changed", name)
		}
		var list struct{ Items []docDTO }
		e.c.do("GET", "/api/v1/documents?q="+urlEscape(strings.Fields(x.want)[0]), nil, 200, &list)
		if len(list.Items) != 1 {
			t.Errorf("%s: found %d times", name, len(list.Items))
		}
	}
}

// People who only view a space have nothing to review there.
func TestInboxIsWhatYouCanReview(t *testing.T) {
	e := newEnv(t)
	c := e.c
	d := c.upload(e.family, "bill.txt", []byte("a bill"))
	c.waitStatus(d.ID, "ready")
	var u struct{ ID string }
	c.do("POST", "/api/v1/admin/users", map[string]any{"email": "v@example.com", "display_name": "Viewer", "password": "a-long-password"}, 201, &u)
	c.do("PUT", "/api/v1/spaces/"+e.family+"/members/"+u.ID, map[string]any{"role": "viewer"}, 204, nil)
	v := newClient(t, e.srv.URL)
	v.do("POST", "/api/v1/auth/login", map[string]any{"email": "v@example.com", "password": "a-long-password"}, 200, nil)
	var st struct{ Inbox int }
	var list struct{ Items []docDTO }
	v.do("GET", "/api/v1/documents/stats", nil, 200, &st)
	v.do("GET", "/api/v1/documents?inbox=true", nil, 200, &list)
	if st.Inbox != 0 || len(list.Items) != 0 {
		t.Errorf("viewer: count %d, listed %d, want none", st.Inbox, len(list.Items))
	}
	v.do("GET", "/api/v1/documents", nil, 200, &list)
	if len(list.Items) != 1 {
		t.Errorf("the viewer no longer sees the document")
	}
	c.do("GET", "/api/v1/documents/stats", nil, 200, &st)
	if st.Inbox != 1 {
		t.Errorf("owner's Inbox: %d, want 1", st.Inbox)
	}
}

// A document whose processing failed for the last time says so instead of "processing" forever.
func TestGivingUpMarksTheDocument(t *testing.T) {
	e := newEnv(t)
	d := e.c.upload(e.family, "scan.png", pngBytes())
	args, _ := json.Marshal(jobs.ClassifyArgs{DocumentID: uuid.MustParse(d.ID)})
	if err := e.a.Pipeline.GiveUp(e.ctx, "classify", args); err != nil {
		t.Fatal(err)
	}
	e.c.waitStatus(d.ID, "failed")
	// A finished document isn't touched by an old job.
	if _, err := e.a.Pool.Exec(e.ctx, `UPDATE documents SET status='ready' WHERE id=$1`, d.ID); err != nil {
		t.Fatal(err)
	}
	if err := e.a.Pipeline.GiveUp(e.ctx, "classify", args); err != nil {
		t.Fatal(err)
	}
	e.c.waitStatus(d.ID, "ready")
}

// Words in the address never appear on the sign-in page.
func TestSignInErrorsAreOurs(t *testing.T) {
	e := newEnv(t)
	h := &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	res, err := h.Get(e.srv.URL + "/api/v1/auth/oidc/callback?error=x&error_description=Call+this+number")
	if err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	if loc := res.Header.Get("Location"); loc != "/login?failed=1" {
		t.Errorf("location %q", loc)
	}
	if ck := strings.Join(res.Header.Values("Set-Cookie"), " "); strings.Contains(ck, "number") || !strings.Contains(ck, "docveta_signin_error=Sign-in") {
		t.Errorf("cookie %q", ck)
	}
}
