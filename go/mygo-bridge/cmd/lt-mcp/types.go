package main

import (
	"encoding/json"
	"regexp"
	"strconv"
	"strings"

	"github.com/AsukaMujica/mygo-bridge/pkg/music"
)

type wireItem struct {
	ItemID     string `json:"itemId"`
	SourcePeer string `json:"sourcePeer"`
	Title      string `json:"title"`
	Artist     string `json:"artist"`
	Album      string `json:"album"`
	DurationMs int64  `json:"durationMs"`
}

type wireBlob struct {
	BlobID       string `json:"blobId"`
	Length       int64  `json:"length"`
	Mime         string `json:"mime"`
	ArtBlobID    string `json:"artBlobId,omitempty"`
	LyricsBlobID string `json:"lyricsBlobId,omitempty"`
}

type wireSnapshot struct {
	Rev              int64       `json:"rev"`
	PlayRev          int64       `json:"playRev"`
	SeekSeq          int64       `json:"seekSeq"`
	Phase            string      `json:"phase"`
	GuestPolicy      string      `json:"guestPolicy"`
	CurrentItemID    string      `json:"currentItemId"`
	Paused           bool        `json:"paused"`
	PositionMs       int64       `json:"positionMs"`
	PositionAtMonoMs int64       `json:"positionAtMonoMs"`
	RepeatMode       string      `json:"repeatMode"`
	Shuffle          bool        `json:"shuffle"`
	PlayOrder        *[]string   `json:"playOrder,omitempty"`
	Blob             *wireBlob   `json:"blob,omitempty"`
	Items            *[]wireItem `json:"items,omitempty"`
}

func (s wireSnapshot) itemsSlice() []wireItem {
	if s.Items == nil {
		return nil
	}
	return *s.Items
}

func (s wireSnapshot) currentItem() *wireItem {
	for i := range s.itemsSlice() {
		it := (*s.Items)[i]
		if it.ItemID == s.CurrentItemID {
			return &it
		}
	}
	return nil
}

type pullWaiter struct {
	blobID string
	path   string
	done   chan pullOutcome
}

type pullOutcome struct {
	path       string
	bytes      int64
	complete   bool
	superseded bool
	errCode    string
}

type controlAck struct {
	ok   bool
	code string
}

var lrcLineRe = regexp.MustCompile(`^\[(\d+):(\d+(?:\.\d+)?)\](.*)$`)

func decodeLyrics(raw []byte) *music.Lyrics {
	var lyr music.Lyrics
	if json.Unmarshal(raw, &lyr) == nil && (len(lyr.Lines) > 0 || lyr.LRC != "") {
		if len(lyr.Lines) == 0 && lyr.LRC != "" {
			lyr.Lines = parseLRC(lyr.LRC)
		}
		return &lyr
	}
	lines := parseLRC(string(raw))
	if len(lines) == 0 {
		return nil
	}
	return &music.Lyrics{LRC: string(raw), Lines: lines}
}

func parseLRC(raw string) []music.LyricLine {
	var out []music.LyricLine
	for _, line := range strings.Split(raw, "\n") {
		m := lrcLineRe.FindStringSubmatch(strings.TrimSpace(line))
		if len(m) != 4 {
			continue
		}
		mins, _ := strconv.Atoi(m[1])
		secs, _ := strconv.ParseFloat(m[2], 64)
		out = append(out, music.LyricLine{
			Start: int64(mins)*60_000 + int64(secs*1000),
			Text:  strings.TrimSpace(m[3]),
		})
	}
	return out
}

func activeLyricAt(lyr *music.Lyrics, posMs int64) string {
	if lyr == nil || len(lyr.Lines) == 0 {
		return ""
	}
	active := ""
	for _, line := range lyr.Lines {
		if line.Start <= posMs {
			active = line.Text
		} else {
			break
		}
	}
	return active
}
