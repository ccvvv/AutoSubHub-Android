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
	started   time.Time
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
		started:  time.Now(),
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
	elapsed := time.Since(l.started)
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
		Saturated: (samples >= 10 && saturationSamples*100 >= samples*70) ||
			(wait >= 250*time.Millisecond && wait >= elapsed/10),
	}
}

type limitedConn struct {
	net.Conn
	limiter *bandwidthLimiter
	ctx     context.Context
	cancel  context.CancelFunc
}

func newLimitedConn(conn net.Conn, limiter *bandwidthLimiter) net.Conn {
	ctx, cancel := context.WithCancel(context.Background())
	return &limitedConn{Conn: conn, limiter: limiter, ctx: ctx, cancel: cancel}
}

func (c *limitedConn) Read(buffer []byte) (int, error) {
	if len(buffer) > limiterChunkBytes {
		buffer = buffer[:limiterChunkBytes]
	}
	n, err := c.Conn.Read(buffer)
	if n > 0 {
		if waitErr := c.limiter.wait(c.ctx, n); waitErr != nil {
			return 0, waitErr
		}
		c.limiter.recordBytes(n)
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
		if err := c.limiter.wait(c.ctx, size); err != nil {
			return total, err
		}
		n, err := c.Conn.Write(buffer[:size])
		if n > 0 {
			total += n
			c.limiter.recordBytes(n)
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
