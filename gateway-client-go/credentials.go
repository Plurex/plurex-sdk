package plurex

import (
	"fmt"

	"google.golang.org/protobuf/proto"

	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
)

// AccountCredential is a key and its secret, and the provider they belong to: an exchange, or a paper host. Use it to
// call your account with that provider, and that provider's venue if the venue takes a key. Neither the client nor a
// gateway stores it. Printing it, or writing it as JSON, never shows its secret.
// [APIKeyCredential] is the one kind.
type AccountCredential interface {
	fmt.Stringer
	// ProviderID is the provider that the key is for, such as bybit or bybit-paper.
	ProviderID() string
	// Key is the key, without its secret.
	Key() string

	serialized() string
}

// sealed returns the credential as it is sent. It is a function because fmt prints a function as an address, so the
// secret is never shown, even where fmt cannot call String.
type sealed func() string

// APIKeyCredential is an API key: an exchange's, or a paper account's.
type APIKeyCredential struct {
	providerID, key string
	message         sealed
}

// NewAPIKeyCredential makes the credential of an account with the provider providerID, such as bybit or bybit-paper. It
// fails if a part is empty, for example because an environment variable is not set.
func NewAPIKeyCredential(providerID, key, secret string) (*APIKeyCredential, error) {
	return newAPIKey(providerID, key, secret, nil)
}

// NewAPIKeyCredentialWithPassphrase is NewAPIKeyCredential for an exchange that gives a key a passphrase as well as a
// secret.
func NewAPIKeyCredentialWithPassphrase(providerID, key, secret, passphrase string) (*APIKeyCredential, error) {
	if passphrase == "" {
		return nil, missing(providerID, "passphrase")
	}
	return newAPIKey(providerID, key, secret, &passphrase)
}

func newAPIKey(providerID, key, secret string, passphrase *string) (*APIKeyCredential, error) {
	if err := checkParts(providerID, key, secret); err != nil {
		return nil, err
	}
	message, err := serialize(&commonv1.Credential{
		ProviderId: providerID,
		Credential: &commonv1.Credential_ApiKey_{
			ApiKey: &commonv1.Credential_ApiKey{Key: key, Secret: secret, Passphrase: passphrase},
		},
	})
	if err != nil {
		return nil, err
	}
	return &APIKeyCredential{providerID, key, message}, nil
}

// ProviderID is the provider that the key is for.
func (c *APIKeyCredential) ProviderID() string { return c.providerID }

// Key is the key, without its secret.
func (c *APIKeyCredential) Key() string { return c.key }

// String is the credential's type, provider and key. The secret is left out.
func (c *APIKeyCredential) String() string {
	return fmt.Sprintf("APIKeyCredential(providerID=%s, key=%s)", c.providerID, c.key)
}

func (c *APIKeyCredential) serialized() string { return c.message() }

func serialize(credential *commonv1.Credential) (sealed, error) {
	message, err := proto.Marshal(credential)
	if err != nil {
		return nil, fmt.Errorf("the credential of %s cannot be sent: %w", credential.GetProviderId(), err)
	}
	return func() string { return string(message) }, nil
}

func checkParts(providerID, key, secret string) error {
	switch {
	case providerID == "":
		return fmt.Errorf("the credential has no provider")
	case key == "":
		return missing(providerID, "key")
	case secret == "":
		return missing(providerID, "secret")
	}
	return nil
}

func missing(providerID, part string) error {
	return fmt.Errorf("the credential of %s has no %s", providerID, part)
}
