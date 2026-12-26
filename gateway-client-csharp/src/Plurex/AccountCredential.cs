using Google.Protobuf;
using Plurex.Common.V1;

namespace Plurex;

/// <summary>
/// A key and its secret, and the provider they belong to: an exchange, or a paper host. You call an
/// account with it, on the host that takes that provider's credentials; a venue that names that
/// provider is called with it too. You keep it. Printing it never shows its secret.
/// </summary>
/// <remarks>
/// An exchange's key and a paper account's key have separate types, <see cref="ApiKeyCredential"/>
/// and <see cref="PaperApiKeyCredential"/>, so that one is never mistaken for the other.
/// </remarks>
public abstract class AccountCredential : IEquatable<AccountCredential>
{
    // The message as the contract has it, secret and all. Its own ToString prints the secret.
    private readonly Credential _message;

    private protected AccountCredential(Credential message, string key)
    {
        if (ContractRules.Broken(message) is { } broken)
            throw new ArgumentException(
                $"The credential breaks the contract's rules: {broken.Message}"
            );
        _message = message;
        Key = key;
    }

    /// <summary>The provider the key is held with, such as <c>bybit</c> or <c>bybit-paper</c>.</summary>
    public string ProviderId => _message.ProviderId;

    /// <summary>The key, without its secret.</summary>
    public string Key { get; }

    // An environment variable that is not set gives null, so the part that is missing is named.
    private protected static void ThrowIfMissing(string providerId, string key, string secret)
    {
        ArgumentNullException.ThrowIfNull(providerId);
        ArgumentNullException.ThrowIfNull(key);
        ArgumentNullException.ThrowIfNull(secret);
    }

    internal byte[] ToByteArray() => _message.ToByteArray();

    /// <summary>The credential's type, provider and key. The secret is left out.</summary>
    public sealed override string ToString() => $"{GetType().Name}({ProviderId}, {Key}, ***)";

    /// <summary>Whether two credentials are the same one, secret included.</summary>
    public bool Equals(AccountCredential? other) =>
        other is not null && _message.Equals(other._message);

    /// <inheritdoc/>
    public sealed override bool Equals(object? obj) => Equals(obj as AccountCredential);

    /// <inheritdoc/>
    public sealed override int GetHashCode() => _message.GetHashCode();
}

/// <summary>An exchange's API key, as made at the exchange, for a host that trades real money.</summary>
public sealed class ApiKeyCredential : AccountCredential
{
    /// <summary>A key made at an exchange.</summary>
    /// <param name="providerId">The exchange the key was made at, such as <c>bybit</c>.</param>
    /// <param name="key">The key.</param>
    /// <param name="secret">Its secret.</param>
    /// <param name="passphrase">For an exchange that gives a key a passphrase as well as a
    /// secret.</param>
    /// <exception cref="ArgumentException">A part is missing or empty.</exception>
    public ApiKeyCredential(string providerId, string key, string secret, string? passphrase = null)
        : base(Message(providerId, key, secret, passphrase), key) { }

    private static Credential Message(
        string providerId,
        string key,
        string secret,
        string? passphrase
    )
    {
        ThrowIfMissing(providerId, key, secret);
        var apiKey = new Credential.Types.ApiKey { Key = key, Secret = secret };
        if (passphrase is not null)
            apiKey.Passphrase = passphrase;
        return new Credential { ProviderId = providerId, ApiKey = apiKey };
    }
}

/// <summary>
/// A paper account's API key, as issued by Plurex, for a paper host. Its key starts with
/// <c>plxp_</c>.
/// </summary>
public sealed class PaperApiKeyCredential : AccountCredential
{
    /// <summary>A key made for a paper account.</summary>
    /// <param name="providerId">The paper host's provider, such as <c>bybit-paper</c>.</param>
    /// <param name="key">The key, which starts with <c>plxp_</c>.</param>
    /// <param name="secret">Its secret.</param>
    /// <exception cref="ArgumentException">A part is missing or empty, or the key is not a paper
    /// API key.</exception>
    public PaperApiKeyCredential(string providerId, string key, string secret)
        : base(Message(providerId, key, secret), key) { }

    private static Credential Message(string providerId, string key, string secret)
    {
        ThrowIfMissing(providerId, key, secret);
        return new Credential
        {
            ProviderId = providerId,
            PaperApiKey = new Credential.Types.PaperApiKey { Key = key, Secret = secret },
        };
    }
}
