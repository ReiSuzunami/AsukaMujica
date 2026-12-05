package music

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
)

// useImageHeaders sets ImageHeaders for a test, putting back what was there.
func useImageHeaders(t *testing.T, f func(*url.URL) map[string]string) {
	was := ImageHeaders
	ImageHeaders = f
	t.Cleanup(func() { ImageHeaders = was })
}

// A picture is asked for with the headers its source gives for it, such as
// the cookie of the session it keeps its covers behind.
func TestFetchWithImageHeaders(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Cookie") != "music-token=abc" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		w.Write([]byte("cover"))
	}))
	defer srv.Close()
	useImageHeaders(t, func(u *url.URL) map[string]string {
		return map[string]string{"Cookie": "music-token=abc"}
	})
	if b, err := Fetch(srv.URL + "/cover?id=1"); err != nil || string(b) != "cover" {
		t.Fatalf("got %q, %v", b, err)
	}
}

// Headers given for a host go no further than it: a redirect to another is
// asked for without them, so a source's token never reaches a stranger.
// Go itself only kept Cookie and Authorization back.
func TestHeadersStayOnTheirHost(t *testing.T) {
	var leaked string
	other := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		leaked = r.Header.Get("X-Token")
		w.Write([]byte("cover"))
	}))
	defer other.Close()
	// 127.0.0.1 and localhost are other hosts, as far as headers go.
	port := must(url.Parse(other.URL)).Port()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "http://localhost:"+port+"/c.jpg", http.StatusFound)
	}))
	defer srv.Close()
	useImageHeaders(t, func(u *url.URL) map[string]string {
		if u.Hostname() != "127.0.0.1" {
			return nil
		}
		return map[string]string{"X-Token": "secret"}
	})
	if _, err := Fetch(srv.URL + "/c.jpg"); err != nil {
		t.Fatal(err)
	}
	if leaked != "" {
		t.Errorf("the redirect took the header along: %q", leaked)
	}
}

func TestHeadersStayUnifiedRedirectMatrix(t *testing.T) {
	// 1. Cross-site 302 strips credentials (Cookie, X-Token) while preserving Referer & User-Agent.
	var leakedTok, leakedCookie, keptReferer, keptUA string
	other := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		leakedTok = r.Header.Get("X-Token")
		leakedCookie = r.Header.Get("Cookie")
		keptReferer = r.Header.Get("Referer")
		keptUA = r.Header.Get("User-Agent")
		w.WriteHeader(http.StatusOK)
	}))
	defer other.Close()
	port := must(url.Parse(other.URL)).Port()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "http://localhost:"+port+"/c.jpg", http.StatusFound)
	}))
	defer srv.Close()
	useImageHeaders(t, func(u *url.URL) map[string]string {
		return map[string]string{
			"X-Token": "secret-port",
			"Cookie":  "sid=xyz",
			"Referer": "https://www.bilibili.com/",
		}
	})
	if _, err := Fetch(srv.URL + "/c.jpg"); err != nil {
		t.Fatal(err)
	}
	if leakedTok != "" || leakedCookie != "" {
		t.Fatalf("cross-site redirect leaked credentials: tok=%q cookie=%q", leakedTok, leakedCookie)
	}
	if keptReferer != "https://www.bilibili.com/" || keptUA != Agent {
		t.Fatalf("cross-site redirect dropped non-credential headers: referer=%q ua=%q", keptReferer, keptUA)
	}

	// 2. Subdomain & same-host http->https upgrades keep headers.
	u1 := must(url.Parse("https://example.com/a"))
	uSub := must(url.Parse("https://cdn.example.com/a"))
	uHttp := must(url.Parse("http://example.com/a"))
	if !sameHostOrSubdomain(u1, uSub) {
		t.Fatal("subdomain must match sameHostOrSubdomain")
	}
	if !sameHostOrSubdomain(uHttp, u1) {
		t.Fatal("same-host http->https upgrade must match sameHostOrSubdomain")
	}

	// 3. https -> http downgrade strips credentials AND Referer even on the same host.
	c := HeadersStay(&http.Client{}, "example.com", map[string]string{"Cookie": "s=1", "Referer": "https://example.com/"})
	prev, _ := http.NewRequest("GET", "https://example.com/a", nil)
	next, _ := http.NewRequest("GET", "http://example.com/b", nil)
	next.Header.Set("Cookie", "s=1")
	next.Header.Set("X-Auth-Key", "k1")
	next.Header.Set("Referer", "https://example.com/")
	next.Header.Set("User-Agent", Agent)
	if err := c.CheckRedirect(next, []*http.Request{prev}); err != nil {
		t.Fatal(err)
	}
	if next.Header.Get("Cookie") != "" || next.Header.Get("X-Auth-Key") != "" || next.Header.Get("Referer") != "" {
		t.Fatalf("https->http downgrade leaked headers: %v", next.Header)
	}
	if next.Header.Get("User-Agent") != Agent {
		t.Fatalf("https->http downgrade dropped User-Agent")
	}

	// 4. Bounce A -> B -> A permanently strips credentials even after returning to origin A.
	var bounceLeaked string
	var srvA *httptest.Server
	srvB := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, srvA.URL+"/final.jpg", http.StatusFound)
	}))
	defer srvB.Close()
	srvA = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/start.jpg" {
			http.Redirect(w, r, srvB.URL+"/hop.jpg", http.StatusFound)
			return
		}
		bounceLeaked = r.Header.Get("X-Token")
		w.WriteHeader(http.StatusOK)
	}))
	defer srvA.Close()
	useImageHeaders(t, func(u *url.URL) map[string]string {
		return map[string]string{"X-Token": "bounce-secret"}
	})
	if _, err := Fetch(srvA.URL + "/start.jpg"); err != nil {
		t.Fatal(err)
	}
	if bounceLeaked != "" {
		t.Fatalf("A->B->A bounce redirect re-attached X-Token=%q", bounceLeaked)
	}
}

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

// A picture whose URL says where its size goes, with {size}, as a source
// gives it or escaped, is asked for the size it shows; one shown at no size
// in particular is asked for at the most the app shows one at, and one
// without it as it is.
func TestSizedImageFillsItsPlaceholder(t *testing.T) {
	for _, c := range []struct {
		in   string
		px   int
		want string
	}{
		{"https://img.example.com/a.jpg?param={size}y{size}", 96, "https://img.example.com/a.jpg?param=96y96"},
		{"https://img.example.com/%7Bsize%7D/a.jpg", 240, "https://img.example.com/240/a.jpg"},
		{"https://img.example.com/a.jpg?w={size}", 0, "https://img.example.com/a.jpg?w=600"},
		{"https://img.example.com/a.jpg?size=big", 96, "https://img.example.com/a.jpg?size=big"},
	} {
		if got := SizedImage(c.in, c.px); got != c.want {
			t.Errorf("SizedImage(%q, %d) = %q, want %q", c.in, c.px, got, c.want)
		}
	}
}
