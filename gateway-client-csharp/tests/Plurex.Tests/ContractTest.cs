using System.Runtime.CompilerServices;
using System.Text.RegularExpressions;

namespace Plurex.Tests;

/// <summary>What the client says of the contract, against the contract.</summary>
public sealed class ContractTest
{
    [Fact]
    public void The_codes_are_the_ones_the_contract_lists()
    {
        var contract = File.ReadAllText(
            Path.Combine(Repository(), "gateway-api/src/main/proto/plurex/common/v1/errors.proto")
        );
        var beforeTheMessage = contract.Split("message ErrorDetail")[0];
        var listed = Regex
            .Matches(beforeTheMessage, "^//   ([A-Z][A-Z0-9_]*) ", RegexOptions.Multiline)
            .Select(code => code.Groups[1].Value);

        var ours = typeof(ErrorCodes)
            .GetFields()
            .ToDictionary(code => code.Name, code => (string)code.GetRawConstantValue()!);

        Assert.Equal(listed.Order(), ours.Values.Order());
        Assert.All(ours, code =>
            Assert.Equal(code.Key.ToUpperInvariant(), code.Value.Replace("_", ""))
        );
    }

    private static string Repository([CallerFilePath] string here = "") =>
        Path.GetFullPath(Path.Combine(Path.GetDirectoryName(here)!, "../../.."));
}
