using Buf.Validate;
using Google.Protobuf;
using Google.Protobuf.Reflection;
using Plurex.Assets.V1;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;
using Plurex.Execution.Venues.V1;
using Plurex.Paper.V1;

namespace Plurex;

/// <summary>
/// The rules written in the contract, and whether a message keeps them. This is the only place that
/// knows which library reads them.
/// </summary>
internal static class ContractRules
{
    private static readonly Celly.Protovalidate.Validator Validator = new(Files());

    /// <summary>
    /// The rules <paramref name="message"/> breaks, as the gateway would say them; null when it
    /// breaks none.
    /// </summary>
    internal static ErrorDetail? Broken(IMessage message)
    {
        var violations = Validator.Validate(message);
        if (violations.Count == 0)
            return null;
        var detail = new ErrorDetail { Code = ErrorCodes.ValidationFailed };
        foreach (var violation in violations)
        {
            var issue = new ErrorDetail.Types.Issue { Message = Words(violation) };
            var path = string.Join('.', violation.Field?.Elements.Select(at => at.FieldName) ?? []);
            if (path.Length > 0)
                issue.Path = path;
            detail.Issues.Add(issue);
        }
        detail.Message = string.Join(
            "; ",
            detail.Issues.Select(issue =>
                issue.HasPath ? $"{issue.Path}: {issue.Message}" : issue.Message
            )
        );
        return detail;
    }

    /// <summary>What a rule says when it is broken. The library has no words for some of them.</summary>
    private static string Words(Violation violation)
    {
        if (violation.Message.Length > 0)
            return violation.Message;
        return violation.RuleId switch
        {
            // A oneof is named by its last element, which has no field number.
            "required"
                when violation.Field?.Elements.LastOrDefault() is { HasFieldNumber: false } =>
                "exactly one field is required in oneof",
            "required" => "value is required",
            "enum.defined_only" => "value must be one of the defined enum values",
            _ => $"value breaks the rule {violation.RuleId}",
        };
    }

    /// <summary>Every file of the contract: the services' own, and all that they import.</summary>
    private static FileDescriptor[] Files()
    {
        var found = new HashSet<FileDescriptor>();
        void Add(FileDescriptor file)
        {
            if (file.Package.StartsWith("plurex.", StringComparison.Ordinal) && found.Add(file))
                foreach (var imported in file.Dependencies)
                    Add(imported);
        }
        Add(HostServiceReflection.Descriptor);
        Add(AccountServiceReflection.Descriptor);
        Add(VenueServiceReflection.Descriptor);
        Add(PaperAccountServiceReflection.Descriptor);
        Add(AssetServiceReflection.Descriptor);
        Add(CredentialsReflection.Descriptor);
        return [.. found];
    }
}
