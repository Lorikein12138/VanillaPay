package subscription

import "testing"

func TestUnit_PlanValidationAndChannelCanonicalization(t *testing.T) {
	valid := PlanCommand{Name: LocalizedName{ZhCN: "订阅", En: "Subscription"}, PriceCents: 1, DurationDays: 1, Channels: []string{"wxpay", "alipay"}}
	if err := validatePlan(valid); err != nil {
		t.Fatalf("valid plan rejected: %v", err)
	}
	for _, invalid := range []PlanCommand{
		{Name: LocalizedName{ZhCN: "订阅"}, PriceCents: 0, DurationDays: 1, Channels: []string{"alipay"}},
		{Name: LocalizedName{ZhCN: "订阅"}, PriceCents: 100, DurationDays: 0, Channels: []string{"alipay"}},
		{Name: LocalizedName{ZhCN: "订阅"}, PriceCents: 100, DurationDays: 1, Channels: []string{"unsupported"}},
	} {
		if err := validatePlan(invalid); err == nil {
			t.Errorf("invalid plan unexpectedly accepted: %#v", invalid)
		}
	}
	if got := canonicalChannels(valid.Channels); len(got) != 2 || got[0] != "alipay" || got[1] != "wxpay" {
		t.Fatalf("canonical channel order = %#v", got)
	}
}
