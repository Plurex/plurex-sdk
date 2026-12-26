using System.Reflection;
using System.Runtime.CompilerServices;
using System.Text.Json;
using System.Text.RegularExpressions;
using Google.Protobuf;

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

    /// <summary>
    /// The client's library reads the rules of the contract itself, so its answers are held to
    /// those of the Python client, whose library is made by the people who define the rules.
    /// <c>rules_corpus.py</c> makes the messages and the answers.
    /// </summary>
    [Fact]
    public void The_rules_are_read_as_the_Python_client_reads_them()
    {
        var corpus = Environment.GetEnvironmentVariable("PLUREX_RULES_CORPUS");
        Assert.SkipWhen(
            corpus is null,
            "PLUREX_RULES_CORPUS names no file: rules_corpus.py makes one"
        );

        var client = typeof(GatewayClient).Assembly;
        var kinds = client
            .GetTypes()
            .Where(type => type.IsAssignableTo(typeof(IMessage)))
            .Select(type => ((IMessage)Activator.CreateInstance(type)!).Descriptor)
            .ToDictionary(kind => kind.FullName);
        var broken = client
            .GetType("Plurex.ContractRules", throwOnError: true)!
            .GetMethod("Broken", BindingFlags.Static | BindingFlags.NonPublic)!
            .CreateDelegate<Func<IMessage, Common.V1.ErrorDetail?>>();

        var read = 0;
        var wrong = new List<string>();
        foreach (var line in File.ReadLines(corpus!))
        {
            var entry = JsonDocument.Parse(line).RootElement;
            var message = kinds[entry[0].GetString()!]
                .Parser.ParseFrom(entry[1].GetBytesFromBase64());
            var expected = entry[2]
                .EnumerateArray()
                .Select(issue => $"{issue[0]}: {issue[1]}")
                .Order();
            var issues = (broken(message)?.Issues ?? [])
                .Select(issue => $"{issue.Path}: {issue.Message}")
                .Order();
            read++;
            if (!expected.SequenceEqual(issues))
                wrong.Add(
                    $"{entry[0]} {message}\n  expected {string.Join("; ", expected)}\n  was      {string.Join("; ", issues)}"
                );
        }
        Assert.True(read > 1000, $"The corpus has only {read} messages");
        Assert.True(
            wrong.Count == 0,
            $"{wrong.Count} of {read}:\n{string.Join('\n', wrong.Take(20))}"
        );
    }

    private static string Repository([CallerFilePath] string here = "") =>
        Path.GetFullPath(Path.Combine(Path.GetDirectoryName(here)!, "../../.."));
}
