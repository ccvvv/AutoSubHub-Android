package networkquality

import (
	"context"
	"testing"
	"time"
)

func TestBandwidthLimiterAppliesSharedTokenBudget(t *testing.T) {
	limiter := newBandwidthLimiter(1_000_000) // 125 KB/s, shared by every load connection.
	if limiter == nil {
		t.Fatal("expected an enabled limiter")
	}
	if err := limiter.wait(context.Background(), limiterChunkBytes); err != nil {
		t.Fatal(err)
	}
	started := time.Now()
	if err := limiter.wait(context.Background(), limiterChunkBytes); err != nil {
		t.Fatal(err)
	}
	if elapsed := time.Since(started); elapsed < 80*time.Millisecond {
		t.Fatalf("second connection chunk was not rate limited: %s", elapsed)
	}
}

func TestBandwidthLimiterWaitCanBeCancelled(t *testing.T) {
	limiter := newBandwidthLimiter(1_000_000)
	if err := limiter.wait(context.Background(), limiterChunkBytes); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(20*time.Millisecond, cancel)
	if err := limiter.wait(ctx, limiterChunkBytes); err == nil {
		t.Fatal("expected cancellation while waiting for limiter tokens")
	}
}

func TestUnlimitedDirectionHasDisabledStats(t *testing.T) {
	stats := (*bandwidthLimiter)(nil).snapshot()
	if stats.Enabled || stats.LimitBPS != 0 {
		t.Fatalf("unexpected unlimited stats: %+v", stats)
	}
}


func TestLimiterSaturationRequiresSustainedNearCapDelivery(t *testing.T) {
	active := 10 * time.Second
	if !limiterSaturated(5_000_000, 6_000_000, active, 100) {
		t.Fatal("expected a sustained transfer near the 5 Mbps cap to be saturated")
	}
	if limiterSaturated(5_000_000, 4_000_000, active, 100) {
		t.Fatal("a naturally slower transfer must not be classified as saturated")
	}
	if limiterSaturated(5_000_000, 6_000_000, 500*time.Millisecond, 100) {
		t.Fatal("a short burst must not be classified as sustained saturation")
	}
	if limiterSaturated(5_000_000, 6_000_000, active, 9) {
		t.Fatal("insufficient samples must not be classified as saturation")
	}
}
