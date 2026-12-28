using Egypay.Gateway;
using Xunit;

namespace Egypay.Tests.Conformance;

/// <summary>Every case under spec/vectors, one theory row per id.</summary>
public sealed class VectorTests
{
    public static TheoryData<string> Cases()
    {
        var data = new TheoryData<string>();
        foreach (var suite in Vectors.Suites)
        {
            foreach (var c in suite.Cases)
            {
                data.Add(c.Id);
            }
        }
        return data;
    }

    [Theory]
    [MemberData(nameof(Cases))]
    public async Task Vector(string id)
    {
        var c = Vectors.Case(id);
        var handler = HandlerRegistry.Instance.Get(c.Operation);
        if (handler is null)
        {
            var missing = $"no operation `{c.Operation}` in the .NET dispatcher";
            Report.Fail(id, missing);
            Assert.Fail(missing);
            return;
        }
        string message;
        try
        {
            var actual = await handler(Ctx.Background, c);
            message = Vectors.Diff(actual, c.Expected);
        }
        catch (NotPortedException e)
        {
            Assert.Skip(e.Message);
            return;
        }
        catch (NotImplementedException e)
        {
            Assert.Skip(e.Message);
            return;
        }
        catch (Exception e)
        {
            message = "threw: " + e;
        }
        if (message.Length > 0)
        {
            Report.Fail(id, message);
            Assert.Fail(message);
        }
        Report.Pass(id);
    }
}
