using Google.Protobuf;
using Plurex.Common.V1;

namespace Plurex;

/// <summary>
/// A key and its secret, and the provider they belong to: an exchange, or a paper host. Use it to
/// call your account with that provider, and that provider's venue if the venue takes a key.
/// Neither the client nor a gateway stores it. Printing it never shows its secret.
/// </summary>
public abstract class AccountCredential : IEquatable<AccountCredential>
{
    // The contract's message, with the secret in it. Its ToString prints the secret.
    private readonly Credential _message;

    private protected AccountCredential(Credential message, string key)
    {
        _message = message;
        Key = key;
    }

    /// <summary>The provider that the key is for, such as <c>bybit</c> or
    /// <c>bybit-paper</c>.</summary>
    public string ProviderId => _message.ProviderId;

    /// <summary>The key, without its secret.</summary>
    public string Key { get; }

    // An environment variable that is not set gives null, so the error names the missing part.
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

/// <summary>An API key: an exchange's, or a paper account's.</summary>
public sealed class ApiKeyCredential : AccountCredential
{
    /// <summary>An API key and the provider that it is for.</summary>
    /// <param name="providerId">The provider, such as <c>bybit</c> or <c>bybit-paper</c>.</param>
    /// <param name="key">The key.</param>
    /// <param name="secret">Its secret.</param>
    /// <param name="passphrase">For an exchange that gives a key a passphrase as well as a
    /// secret.</param>
    /// <exception cref="ArgumentNullException">A part is missing.</exception>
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
