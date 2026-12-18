package gateway

import (
	"encoding/json"
	"fmt"
	"slices"
)

// Method kinds.
const (
	MethodCard             = "card"
	MethodWallet           = "wallet"
	MethodFawryReference   = "fawry_reference"
	MethodKiosk            = "kiosk"
	MethodBnpl             = "bnpl"
	MethodBankInstallments = "bank_installments"
	MethodMeeza            = "meeza"
	MethodApplePay         = "apple_pay"
	MethodInstaPay         = "instapay"
	MethodPayPal           = "paypal"
	MethodGooglePay        = "google_pay"
	MethodLink             = "link"
	MethodOther            = "other"
)

var (
	methodKinds = []string{MethodCard, MethodWallet, MethodFawryReference, MethodKiosk, MethodBnpl,
		MethodBankInstallments, MethodMeeza, MethodApplePay, MethodInstaPay, MethodPayPal,
		MethodGooglePay, MethodLink, MethodOther}
	walletProviders = []string{"vodafone_cash", "orange_cash", "etisalat_cash", "we_pay", "any"}
	kioskNetworks   = []string{"aman", "masary", "any"}
	bnplProviders   = []string{"valu", "souhoola", "shahry", "sympl", "halan", "contact", "any"}
)

// Method is how a customer pays: a tagged value, {"type": "wallet", "provider": "vodafone_cash"}.
type Method struct {
	// Type is the kind (card, wallet, kiosk, ...).
	Type string
	// Provider is the wallet or BNPL provider (wallet, bnpl).
	Provider string
	// Network is the kiosk network (kiosk).
	Network string
	// Value is a provider-specific method (other).
	Value string
}

// Common methods.
var (
	Card         = Method{Type: MethodCard}
	VodafoneCash = Method{Type: MethodWallet, Provider: "vodafone_cash"}
	Valu         = Method{Type: MethodBnpl, Provider: "valu"}
	Aman         = Method{Type: MethodKiosk, Network: "aman"}
	Masary       = Method{Type: MethodKiosk, Network: "masary"}
)

// Wallet is a mobile wallet of provider.
func Wallet(provider string) Method { return Method{Type: MethodWallet, Provider: provider} }

// Kiosk is a kiosk network.
func Kiosk(network string) Method { return Method{Type: MethodKiosk, Network: network} }

// Bnpl is a buy-now-pay-later provider.
func Bnpl(provider string) Method { return Method{Type: MethodBnpl, Provider: provider} }

// OtherMethod is a provider-specific method.
func OtherMethod(value string) Method { return Method{Type: MethodOther, Value: value} }

// Simple is a method without details (card, meeza, apple_pay, ...).
func Simple(kind string) Method { return Method{Type: kind} }

// Kind is the method's type name.
func (m Method) Kind() string { return m.Type }

// IsReferenceCode reports a method paid with a reference code (Fawry, kiosks).
func (m Method) IsReferenceCode() bool {
	return m.Type == MethodFawryReference || m.Type == MethodKiosk
}

// String is "card", "wallet:vodafone_cash", "kiosk:aman", "other:x".
func (m Method) String() string {
	switch m.Type {
	case MethodOther:
		return "other:" + m.Value
	case MethodWallet, MethodBnpl:
		return m.Type + ":" + m.Provider
	case MethodKiosk:
		return "kiosk:" + m.Network
	}
	return m.Type
}

// MarshalJSON writes the tagged form.
func (m Method) MarshalJSON() ([]byte, error) {
	out := map[string]string{"type": m.Type}
	switch m.Type {
	case MethodWallet, MethodBnpl:
		out["provider"] = m.Provider
	case MethodKiosk:
		out["network"] = m.Network
	case MethodOther:
		out["value"] = m.Value
	}
	return json.Marshal(out)
}

// UnmarshalJSON reads and validates the tagged form.
func (m *Method) UnmarshalJSON(data []byte) error {
	var raw struct {
		Type     string `json:"type"`
		Provider string `json:"provider"`
		Network  string `json:"network"`
		Value    string `json:"value"`
	}
	if err := UnmarshalJSON(data, &raw); err != nil {
		return err
	}
	if !slices.Contains(methodKinds, raw.Type) {
		return fmt.Errorf("unknown payment method type %q", raw.Type)
	}
	switch raw.Type {
	case MethodWallet:
		if !slices.Contains(walletProviders, raw.Provider) {
			return fmt.Errorf("unknown wallet provider %q", raw.Provider)
		}
	case MethodBnpl:
		if !slices.Contains(bnplProviders, raw.Provider) {
			return fmt.Errorf("unknown bnpl provider %q", raw.Provider)
		}
	case MethodKiosk:
		if !slices.Contains(kioskNetworks, raw.Network) {
			return fmt.Errorf("unknown kiosk network %q", raw.Network)
		}
	}
	*m = Method{Type: raw.Type}
	switch raw.Type {
	case MethodWallet, MethodBnpl:
		m.Provider = raw.Provider
	case MethodKiosk:
		m.Network = raw.Network
	case MethodOther:
		m.Value = raw.Value
	}
	return nil
}
