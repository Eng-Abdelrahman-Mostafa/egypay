package gateway

// Status is a payment's status.
type Status string

// The ten statuses.
const (
	StatusPending           Status = "pending"
	StatusRequiresAction    Status = "requires_action"
	StatusAuthorized        Status = "authorized"
	StatusPaid              Status = "paid"
	StatusPartiallyRefunded Status = "partially_refunded"
	StatusRefunded          Status = "refunded"
	StatusVoided            Status = "voided"
	StatusFailed            Status = "failed"
	StatusExpired           Status = "expired"
	StatusCancelled         Status = "cancelled"
)

// AllStatuses lists every status.
var AllStatuses = []Status{
	StatusPending, StatusRequiresAction, StatusAuthorized, StatusPaid, StatusPartiallyRefunded,
	StatusRefunded, StatusVoided, StatusFailed, StatusExpired, StatusCancelled,
}

// ParseStatus parses a status name.
func ParseStatus(value string) (Status, error) {
	for _, s := range AllStatuses {
		if string(s) == value {
			return s, nil
		}
	}
	return "", ErrInvalidRequest("`%s` is not a payment status", value)
}

// UnmarshalJSON validates the status.
func (s *Status) UnmarshalJSON(data []byte) error {
	var text string
	if err := UnmarshalJSON(data, &text); err != nil {
		return err
	}
	parsed, err := ParseStatus(text)
	if err != nil {
		return err
	}
	*s = parsed
	return nil
}

// IsPaid: the money arrived (paid, partially or fully refunded).
func (s Status) IsPaid() bool {
	return s == StatusPaid || s == StatusPartiallyRefunded || s == StatusRefunded
}

// IsOpen: the payment can still be paid.
func (s Status) IsOpen() bool {
	return s == StatusPending || s == StatusRequiresAction || s == StatusAuthorized
}

// IsUnsuccessful: failed, expired, cancelled or voided.
func (s Status) IsUnsuccessful() bool {
	return s == StatusFailed || s == StatusExpired || s == StatusCancelled || s == StatusVoided
}

func (s Status) rank() int {
	switch s {
	case StatusPending:
		return 0
	case StatusRequiresAction:
		return 1
	case StatusAuthorized:
		return 2
	case StatusFailed, StatusExpired, StatusCancelled:
		return 3
	case StatusPaid:
		return 4
	case StatusPartiallyRefunded:
		return 5
	}
	return 6
}

// CanTransitionTo reports whether a payment may move from s to next (forward only; late money
// after a failure is allowed and flagged by the payments layer).
func (s Status) CanTransitionTo(next Status) bool {
	if s == next {
		return false
	}
	switch s {
	case StatusRefunded, StatusVoided:
		return false
	case StatusFailed, StatusExpired, StatusCancelled:
		return next == StatusAuthorized || next == StatusPaid
	case StatusPaid, StatusPartiallyRefunded:
		return next == StatusPartiallyRefunded || next == StatusRefunded || next == StatusVoided
	case StatusAuthorized:
		return next != StatusPending && next != StatusRequiresAction
	}
	return next.rank() > s.rank()
}
