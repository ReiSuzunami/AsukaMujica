package bridgecore

import (
	"encoding/json"
	"errors"
	"fmt"

	"github.com/AsukaMujica/mygo-bridge/pkg/music"
	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

func isIdempotentReadMethod(method string) bool {
	switch method {
	case "account", "home", "browse", "search", "suggest",
		"recent", "liked", "isLiked", "album", "artist", "savedAlbums",
		"playlists", "playlist", "shows", "show", "stations",
		"comments", "lyrics", "stream", "remoteState", "remoteDevices":
		return true
	default:
		return false
	}
}

// Call dispatches any of the 46 MyGoMusic plugin methods by exact upstream export name.
// Retries once if the task was never dispatched (ErrNotDispatched) or if a read-only
// call was interrupted by a concurrent VM hot reload (ErrRetired). Never retries signIn
// or non-idempotent mutating methods once dispatched.
func (m *Manager) Call(pluginID, method string, paramsJSON []byte) (any, error) {
	res, err := m.callOnce(pluginID, method, paramsJSON)
	if method == "signIn" {
		return res, err
	}
	if errors.Is(err, plugin.ErrNotDispatched) || (errors.Is(err, plugin.ErrRetired) && isIdempotentReadMethod(method)) {
		return m.callOnce(pluginID, method, paramsJSON)
	}
	return res, err
}

func (m *Manager) callOnce(pluginID, method string, paramsJSON []byte) (any, error) {
	if method == "signIn" {
		res, err := m.SignIn(pluginID, "")
		if err != nil {
			return nil, err
		}
		return res.Account, nil
	}
	p, release, err := m.acquirePlugin(pluginID)
	if err != nil {
		return nil, err
	}
	defer release()

	unmarshal := func(dst any) error {
		if len(paramsJSON) == 0 || string(paramsJSON) == "null" {
			return nil
		}
		return json.Unmarshal(paramsJSON, dst)
	}

	switch method {
	// Account & settings (3; signIn handled above)
	case "signOut":
		return nil, p.SignOut()
	case "account":
		return p.Account()
	case "setSetting":
		var a struct {
			Key   string `json:"key"`
			Value string `json:"value"`
		}
		if err := unmarshal(&a); err != nil {
			return &SetSettingResult{Persisted: false}, err
		}
		persisted, err := p.SetSettingWithStatus(a.Key, a.Value)
		return &SetSettingResult{Persisted: persisted}, err

	// Browse & search (4)
	case "home":
		return p.Home()
	case "browse":
		var a struct {
			Page string `json:"page"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Browse(a.Page)
	case "search":
		var a struct {
			Query  string           `json:"query"`
			Kind   music.SearchKind `json:"kind"`
			Offset int              `json:"offset"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Search(a.Query, a.Kind, a.Offset)
	case "suggest":
		var a struct {
			Query string `json:"query"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Suggest(a.Query)

	// History & liked (6)
	case "recent":
		return p.Recent()
	case "played":
		var a struct {
			ID string `json:"id"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		p.Played(music.Track{ID: a.ID})
		return nil, nil
	case "liked":
		var a struct {
			Offset int `json:"offset"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Liked(a.Offset)
	case "isLiked":
		var a struct {
			IDs []string `json:"ids"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.IsLiked(a.IDs)
	case "like":
		var a struct {
			ID string `json:"id"`
			On bool   `json:"on"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.Like(a.ID, a.On)
	case "likeEpisode":
		var a struct {
			ID string `json:"id"`
			On bool   `json:"on"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.LikeEpisode(a.ID, a.On)

	// Album & artist & saved (5)
	case "album":
		var a struct {
			ID string `json:"id"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Album(a.ID)
	case "artist":
		var a struct {
			ID string `json:"id"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Artist(a.ID)
	case "saveAlbum":
		var a struct {
			ID string `json:"id"`
			On bool   `json:"on"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.SaveAlbum(a.ID, a.On)
	case "savedAlbums":
		var a struct {
			Offset int `json:"offset"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.SavedAlbums(a.Offset)
	case "followArtist":
		var a struct {
			ID string `json:"id"`
			On bool   `json:"on"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.FollowArtist(a.ID, a.On)

	// Playlists (9)
	case "playlists":
		return p.Playlists()
	case "playlist":
		var a struct {
			ID string `json:"id"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Playlist(a.ID)
	case "createPlaylist":
		var a struct {
			Name string `json:"name"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.CreatePlaylist(a.Name)
	case "renamePlaylist":
		var a struct {
			ID   string `json:"id"`
			Name string `json:"name"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.RenamePlaylist(a.ID, a.Name)
	case "deletePlaylist":
		var a struct {
			ID string `json:"id"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.DeletePlaylist(a.ID)
	case "addToPlaylist":
		var a struct {
			ID       string   `json:"id"`
			TrackIDs []string `json:"trackIds"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.AddToPlaylist(a.ID, a.TrackIDs)
	case "removeFromPlaylist":
		var a struct {
			ID       string   `json:"id"`
			TrackIDs []string `json:"trackIds"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.RemoveFromPlaylist(a.ID, a.TrackIDs)
	case "movePlaylistTrack":
		var a struct {
			ID   string `json:"id"`
			From int    `json:"from"`
			To   int    `json:"to"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.MovePlaylistTrack(a.ID, a.From, a.To)
	case "savePlaylist":
		var a struct {
			ID string `json:"id"`
			On bool   `json:"on"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.SavePlaylist(a.ID, a.On)

	// Podcasts (3)
	case "shows":
		return p.Shows()
	case "show":
		var a struct {
			ID     string `json:"id"`
			Offset int    `json:"offset"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Show(a.ID, a.Offset)
	case "subscribeShow":
		var a struct {
			ID string `json:"id"`
			On bool   `json:"on"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.SubscribeShow(a.ID, a.On)

	// Stations (2)
	case "stations":
		return p.Stations()
	case "stationNext":
		var a struct {
			ID string `json:"id"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.StationNext(a.ID)

	// Comments (3)
	case "comments":
		var a struct {
			TrackID string `json:"trackId"`
			Offset  int    `json:"offset"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Comments(a.TrackID, a.Offset)
	case "likeComment":
		var a struct {
			TrackID   string `json:"trackId"`
			CommentID string `json:"commentId"`
			On        bool   `json:"on"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.LikeComment(a.TrackID, a.CommentID, a.On)
	case "postComment":
		var a struct {
			TrackID string `json:"trackId"`
			Text    string `json:"text"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.PostComment(a.TrackID, a.Text)

	// Lyrics & stream (2)
	case "lyrics":
		var a struct {
			ID string `json:"id"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Lyrics(a.ID)
	case "stream":
		var a struct {
			ID      string `json:"id"`
			Quality string `json:"quality"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return p.Stream(a.ID, a.Quality)

	// Remote playback (8)
	case "remotePlay":
		var a struct {
			IDs      []string `json:"ids"`
			Start    int      `json:"start"`
			Position int64    `json:"position"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.RemotePlay(a.IDs, a.Start, a.Position)
	case "remotePause":
		return nil, p.RemotePause()
	case "remoteResume":
		return nil, p.RemoteResume()
	case "remoteSeek":
		var a struct {
			Position int64 `json:"position"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.RemoteSeek(a.Position)
	case "remoteVolume":
		var a struct {
			Percent int `json:"percent"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.RemoteVolume(a.Percent)
	case "remoteState":
		return p.RemoteState()
	case "remoteDevices":
		return p.RemoteDevices()
	case "remoteUse":
		var a struct {
			DeviceID string `json:"deviceId"`
		}
		if err := unmarshal(&a); err != nil {
			return nil, err
		}
		return nil, p.RemoteUse(a.DeviceID)

	default:
		return nil, fmt.Errorf("%w: unknown method %q", music.ErrUnsupported, method)
	}
}

// MarshalResult serializes (data, err) into the uniform JSON Envelope.
func MarshalResult(data any, err error) string {
	var env Envelope
	if err == nil {
		env = Envelope{OK: true, Data: data}
	} else {
		env = Envelope{
			OK:    false,
			Data:  data,
			Code:  ErrorCode(err),
			Error: err.Error(),
		}
	}
	b, marshalErr := json.Marshal(env)
	if marshalErr != nil {
		return `{"ok":false,"code":"error","error":"failed to serialize response"}`
	}
	return string(b)
}

// ErrorCode maps typed upstream errors to stable string codes for Kotlin/Asuka.
func ErrorCode(err error) string {
	var needs *plugin.NeedsNewerApp
	switch {
	case errors.Is(err, music.ErrSignIn):
		return "signIn"
	case errors.Is(err, music.ErrSetup):
		return "setup"
	case errors.Is(err, music.ErrUnavailable):
		return "unavailable"
	case errors.Is(err, music.ErrUnsupported):
		return "unsupported"
	case errors.As(err, &needs):
		return "needsNewerApp"
	case errors.Is(err, plugin.ErrOriginConflict):
		return "originConflict"
	case errors.Is(err, ErrPluginBusy):
		return "busy"
	case errors.Is(err, plugin.ErrNoRepo):
		return "noRepo"
	case errors.Is(err, plugin.ErrCancelled):
		return "cancelled"
	case errors.Is(err, plugin.ErrAlreadyInstalled):
		return "alreadyInstalled"
	case errors.Is(err, ErrNotFound):
		return "notFound"
	default:
		return "internalError"
	}
}
