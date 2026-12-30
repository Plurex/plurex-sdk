package plurex

import (
	"fmt"

	"google.golang.org/protobuf/proto"

	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
)

// AccountCredential is a key and its secret, and the provider they belong to: an exchange, or a paper host. You call an
// account with it, on the host that takes that provider's credentials; a venue that names that provider is called with
// it too. You keep it. Printing it, or writing it as JSON, never shows its secret.
//
// It is an [*APIKeyCredential] or a [*PaperAPIKeyCredential]: an exchange's key and a paper account's key have separate
// types, so that one is never mistaken for the other.
type AccountCredential interface {
	fmt.Stringer
	// ProviderID is the provider the key is held with, such as bybit or bybit-paper.
	ProviderID() string
	// Key is the key, without its secret.
	Key() string

	serialized() string
}

// sealed holds a credential as it is sent. It is a function because fmt prints one as an address, and so shows no
// secret even where a credential stands in a field that fmt cannot call String on.
type sealed func() string

// APIKeyCredential is an exchange's API key, as made at the exchange, for a host that trades real money.
type APIKeyCredential struct {
	providerID, key string
	message         sealed
}

// PaperAPIKeyCredential is a paper account's API key, as issued by Plurex, for a paper host. Its key starts with plxp_.
type PaperAPIKeyCredential struct {
	providerID, key string
	message         sealed
}

// NewAPIKeyCredential makes the credential of the exchange providerID, such as bybit. It fails if a part is empty, as
// an environment variable that is not set is.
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

// NewPaperAPIKeyCredential makes the credential of a paper account, on the paper host whose provider is providerID, such
// as bybit-paper. It fails if a part is empty, as an environment variable that is not set is.
func NewPaperAPIKeyCredential(providerID, key, secret string) (*PaperAPIKeyCredential, error) {
	if err := checkParts(providerID, key, secret); err != nil {
		return nil, err
	}
	message, err := serialize(&commonv1.Credential{
		ProviderId: providerID,
		Credential: &commonv1.Credential_PaperApiKey_{
			PaperApiKey: &commonv1.Credential_PaperApiKey{Key: key, Secret: secret},
		},
	})
	if err != nil {
		return nil, err
	}
	return &PaperAPIKeyCredential{providerID, key, message}, nil
}

// ProviderID is the exchange the key was made at.
func (c *APIKeyCredential) ProviderID() string { return c.providerID }

// Key is the key, without its secret.
func (c *APIKeyCredential) Key() string { return c.key }

// String is the credential's type, provider and key. The secret is left out.
func (c *APIKeyCredential) String() string {
	return fmt.Sprintf("APIKeyCredential(providerID=%s, key=%s)", c.providerID, c.key)
}

func (c *APIKeyCredential) serialized() string { return c.message() }

// ProviderID is the paper host's provider.
func (c *PaperAPIKeyCredential) ProviderID() string { return c.providerID }

// Key is the key, without its secret.
func (c *PaperAPIKeyCredential) Key() string { return c.key }

// String is the credential's type, provider and key. The secret is left out.
func (c *PaperAPIKeyCredential) String() string {
	return fmt.Sprintf("PaperAPIKeyCredential(providerID=%s, key=%s)", c.providerID, c.key)
}

func (c *PaperAPIKeyCredential) serialized() string { return c.message() }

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
