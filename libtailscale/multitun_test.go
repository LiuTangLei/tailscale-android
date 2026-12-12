// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"io"
	"os"
	"sync"
	"testing"
	"testing/synctest"

	"github.com/LiuTangLei/wireguard-go/tun"
)

type testTUN struct {
	tun.Device
	events chan tun.Event
}

func (d *testTUN) Events() <-chan tun.Event { return d.events }
func (d *testTUN) Close() error {
	close(d.events)
	return nil
}

func (*testTUN) Read(slab []byte, packets []tun.ReadPacket) (int, error) {
	if slab[tun.ReadPacketSpacing] != 0 {
		return 0, io.EOF
	}
	packets[0] = tun.ReadPacket{Offset: tun.ReadPacketSpacing, Size: 1}
	return 1, nil
}

func (*testTUN) Write(data [][]byte, offset int) (int, error) {
	if data[0][offset] != 0 {
		return 0, io.ErrShortWrite
	}
	return len(data), nil
}

func TestMultiTUNConcurrentReplies(t *testing.T) {
	d := newTUNDevices()
	d.add(&testTUN{events: make(chan tun.Event)})
	d.Up()
	defer d.Close()

	var wg sync.WaitGroup
	for id := range 16 {
		wg.Go(func() {
			slab := make([]byte, 2*tun.ReadPacketSpacing+1)
			packets := make([]tun.ReadPacket, 1)
			data := [][]byte{slab}
			for i := range 100 {
				fail := (id+i)%2 != 0
				want := 1
				var readErr, writeErr error
				if fail {
					want, readErr, writeErr = 0, io.EOF, io.ErrShortWrite
				}
				slab[tun.ReadPacketSpacing] = byte(1 - want)
				if n, err := d.Read(slab, packets); n != want || err != readErr {
					t.Errorf("Read = %d, %v, want %d, %v", n, err, want, readErr)
					return
				}
				if n, err := d.Write(data, tun.ReadPacketSpacing); n != want || err != writeErr {
					t.Errorf("Write = %d, %v, want %d, %v", n, err, want, writeErr)
					return
				}
			}
		})
	}
	wg.Wait()
}

type blockingTUN struct{ *testTUN }

func (d *blockingTUN) Read([]byte, []tun.ReadPacket) (int, error) {
	<-d.events
	return 0, os.ErrClosed
}

func TestMultiTUNReplaceDuringRead(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d := newTUNDevices()
		d.add(&blockingTUN{&testTUN{events: make(chan tun.Event)}})
		d.Up()
		defer d.Close()
		go func() {
			if n, err := d.Read(nil, nil); n != 0 || err != nil {
				t.Errorf("interrupted Read = %d, %v", n, err)
			}
		}()
		synctest.Wait()
		d.add(&testTUN{events: make(chan tun.Event)})
		slab := make([]byte, 2*tun.ReadPacketSpacing+1)
		if n, err := d.Read(slab, make([]tun.ReadPacket, 1)); n != 1 || err != nil {
			t.Errorf("replacement Read = %d, %v", n, err)
		}
		if n, err := d.Write([][]byte{slab}, 0); n != 1 || err != nil {
			t.Errorf("replacement Write = %d, %v", n, err)
		}
	})
}

func TestMultiTUNPendingIO(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d := newTUNDevices()
		d.Up()
		go func() {
			if n, err := d.Write(nil, 0); n != 0 || err != nil {
				t.Errorf("Write after Down = %d, %v", n, err)
			}
		}()
		go func() {
			if n, err := d.Read(nil, nil); n != 0 || err != os.ErrClosed {
				t.Errorf("Read after Close = %d, %v", n, err)
			}
		}()
		synctest.Wait()
		d.Down()
		synctest.Wait()
		d.Close()
	})
}

func TestMultiTUNEventsStop(t *testing.T) {
	for _, pending := range []bool{false, true} {
		synctest.Test(t, func(t *testing.T) {
			d := newTUNDevices()
			dev := &testTUN{events: make(chan tun.Event)}
			d.add(dev)
			dev.events <- tun.EventUp
			if e := <-d.Events(); e != tun.EventUp {
				t.Fatalf("got event %v, want EventUp", e)
			}
			if pending {
				dev.events <- tun.EventDown
			}
			d.Close()
			synctest.Wait()
			select {
			case e := <-d.Events():
				t.Fatalf("event %v forwarded after Close, pending = %v", e, pending)
			default:
			}
		})
	}
}

func BenchmarkMultiTUN(b *testing.B) {
	d := newTUNDevices()
	d.add(&testTUN{events: make(chan tun.Event)})
	d.Up()
	defer d.Close()
	slab := make([]byte, 2*tun.ReadPacketSpacing+defaultMTU)
	packets := make([]tun.ReadPacket, 1)
	data := [][]byte{slab}
	b.Run("Read", func(b *testing.B) {
		for b.Loop() {
			if n, err := d.Read(slab, packets); n != 1 || err != nil {
				b.Fatalf("Read = %d, %v", n, err)
			}
		}
	})
	b.Run("Write", func(b *testing.B) {
		for b.Loop() {
			if n, err := d.Write(data, tun.ReadPacketSpacing); n != 1 || err != nil {
				b.Fatalf("Write = %d, %v", n, err)
			}
		}
	})
}
