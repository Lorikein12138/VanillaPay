package device

import (
	"testing"

	"vanillapay/internal/platform"
)

func TestUnit_DeviceEventAndChannelValidation(t *testing.T) {
	if !uuidPattern.MatchString("123e4567-e89b-12d3-a456-426614174000") {
		t.Fatal("canonical UUID rejected")
	}
	if uuidPattern.MatchString("not-a-uuid") {
		t.Fatal("invalid event identifier accepted")
	}
	for _, channel := range []string{"alipay", "wxpay"} {
		if !platform.ValidPaymentChannel(channel) {
			t.Errorf("valid channel %q rejected", channel)
		}
	}
	if platform.ValidPaymentChannel("unknown") || platform.ValidPaymentChannel("qqpay") {
		t.Fatal("unknown device channel accepted")
	}
}
