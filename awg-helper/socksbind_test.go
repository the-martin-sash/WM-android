package main

import (
	"bytes"
	"testing"
)

func TestClientID(t *testing.T) {
	b := &socksBind{clientID: [3]byte{7, 8, 9}}
	data := []byte{4, 0, 0, 0, 1, 2}
	b.mark(data)
	if !bytes.Equal(data, []byte{4, 7, 8, 9, 1, 2}) {
		t.Fatalf("marked: %v", data)
	}
	b.unmark(data)
	if !bytes.Equal(data, []byte{4, 0, 0, 0, 1, 2}) {
		t.Fatalf("unmarked: %v", data)
	}
	other := []byte{9, 0, 0, 0}
	b.mark(other)
	(&socksBind{}).mark(data)
	if other[1] != 0 || data[1] != 0 {
		t.Fatal("marked what is not ours to mark")
	}
}
