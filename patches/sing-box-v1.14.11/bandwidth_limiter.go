package networkquality

import (
	"context"
	"errors"
	"io"
	"net"
	"sync/atomic"
	"time"

	"golang.org/x/time/rate"
)

const limiterChunkBytes = 16 * 1024

// LimiterStats is emitted by the CLI so the caller can distinguish a true
// limiter-saturated measurement from a node that naturally measured below it.
type LimiterStats struct {
	Enabled   bool  `json:"enabled"`
	LimitBPS  int64 `json:"limit_bps"`
	Bytes     int64 `json:"bytes"`
	WaitMs    int64 `json:"wait_ms"`
	WaitCount          int64 `json:"wait_count"`
	Samples            int64 `json:"samples"`
	SaturationSamples  int64 `json:"saturation_samples"`
	ElapsedMs          int64 `json:"elapsed_ms"`
	Saturated          bool  `json:"saturated"`
}

type bandwidthLimiter struct {
	limitBPS  int64
	limiter   *rate.Limiter
	firstSampleNS atomic.Int64
	lastSampleNS  atomic.Int64
	bytes     atomic.Int64
	waitNS    atomic.Int64
	waitCount         atomic.Int64
	samples           atomic.Int64
	saturationSamples atomic.Int64
}

func newBandwidthLimiter(limitBPS int64) *bandwidthLimiter {
	if limitBPS <= 0 {
		return nil
	}
	bytesPerSecond := rate.Limit(float64(limitBPS) / 8)
	return &bandwidthLimiter{
		limitBPS: limitBPS,
		limiter:  rate.NewLimiter(bytesPerSecond, limiterChunkBytes),
	}
}

func (l *bandwidthLimiter) wait(ctx context.Context, size int) error {
	if l == nil || size <= 0 {
		return nil
	}
	if size > limiterChunkBytes {
		return errors.New("bandwidth limiter chunk exceeds token bucket burst")
	}
	started := time.Now()
	err := l.limiter.WaitN(ctx, size)
	elapsed := time.Since(started)
	l.waitNS.Add(int64(elapsed))
	if elapsed >= time.Millisecond {
		l.waitCount.Add(1)
	}
	l.samples.Add(1)
	if err == nil {
		now := time.Now().UnixNano()
		l.firstSampleNS.CompareAndSwap(0, now)
		for previous := l.lastSampleNS.Load(); now > previous; previous = l.lastSampleNS.Load() {
			if l.lastSampleNS.CompareAndSwap(previous, now) {
				break
			}
		}
	}
	// Token balance is diagnostic telemetry only; it is not saturation proof.
	if l.limiter.Tokens() <= float64(limiterChunkBytes)/4 {
		l.saturationSamples.Add(1)
	}
	return err
}

func (l *bandwidthLimiter) recordBytes(size int) {
	if l != nil && size > 0 {
		l.bytes.Add(int64(size))
	}
}

func (l *bandwidthLimiter) snapshot() LimiterStats {
	if l == nil {
		return LimiterStats{}
	}
	elapsed := time.Duration(0)
	firstSample := l.firstSampleNS.Load()
	lastSample := l.lastSampleNS.Load()
	if firstSample > 0 && lastSample >= firstSample {
		elapsed = time.Duration(lastSample - firstSample)
	}
	wait := time.Duration(l.waitNS.Load())
	samples := l.samples.Load()
	saturationSamples := l.saturationSamples.Load()
	return LimiterStats{
		Enabled:   true,
		LimitBPS:  l.limitBPS,
		Bytes:     l.bytes.Load(),
		WaitMs:    wait.Milliseconds(),
		WaitCount:         l.waitCount.Load(),
		Samples:           samples,
		SaturationSamples: saturationSamples,
		ElapsedMs:         elapsed.Milliseconds(),
		Saturated: limiterSaturated(l.limitBPS, l.bytes.Load(), elapsed, samples),
	}
}

// limiterSaturated requires a sustained transfer window and delivered payload
// close to the configured cap. Token-bucket balance alone is not evidence:
// it can be low during bursts even when the network is slower than the limit.
func limiterSaturated(limitBPS, transferredBytes int64, active time.Duration, samples int64) bool {
	if limitBPS <= 0 || transferredBytes <= 0 || samples < 10 || active < time.Second {
		return false
	}
	observedBPS := float64(transferredBytes) * 8 / active.Seconds()
	return observedBPS >= float64(limitBPS)*0.90
}

type limitedConn struct {
	net.Conn
	downloadLimiter *bandwidthLimiter
	uploadLimiter   *bandwidthLimiter
	ctx             context.Context
	cancel          context.CancelFunc
}

func newLimitedConn(conn net.Conn, downloadLimiter, uploadLimiter *bandwidthLimiter) net.Conn {
	ctx, cancel := context.WithCancel(context.Background())
	return &limitedConn{Conn: conn, downloadLimiter: downloadLimiter, uploadLimiter: uploadLimiter, ctx: ctx, cancel: cancel}
}

func (c *limitedConn) Read(buffer []byte) (int, error) {
	if len(buffer) > limiterChunkBytes {
		buffer = buffer[:limiterChunkBytes]
	}
	n, err := c.Conn.Read(buffer)
	if n > 0 {
		if waitErr := c.downloadLimiter.wait(c.ctx, n); waitErr != nil {
			return 0, waitErr
		}
		c.downloadLimiter.recordBytes(n)
	}
	return n, err
}

func (c *limitedConn) Write(buffer []byte) (int, error) {
	total := 0
	for len(buffer) > 0 {
		size := len(buffer)
		if size > limiterChunkBytes {
			size = limiterChunkBytes
		}
		if err := c.uploadLimiter.wait(c.ctx, size); err != nil {
			return total, err
		}
		n, err := c.Conn.Write(buffer[:size])
		if n > 0 {
			total += n
			c.uploadLimiter.recordBytes(n)
			buffer = buffer[n:]
		}
		if err != nil {
			return total, err
		}
		if n == 0 {
			return total, io.ErrShortWrite
		}
	}
	return total, nil
}

func (c *limitedConn) Close() error {
	c.cancel()
	return c.Conn.Close()
}
