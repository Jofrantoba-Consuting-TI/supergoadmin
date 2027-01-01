using System.Text;
using Jofrantoba.Go.Adapters.Runtime;
using Xunit;

namespace Jofrantoba.Go.Adapters.Tests
{
    /// <summary>
    /// El SHA-256 crypt que usa <c>caching_sha2_password</c> (MySQL) se valida contra el vector público de referencia de
    /// Drepper, sin contenedor. Paridad con VerificadorCachingSha2Test de Java.
    /// </summary>
    public sealed class RuntimeVerificadores
    {
        [Fact]
        public void VectorDeReferenciaSha256Crypt()
        {
            byte[] hash = VerificadorCachingSha2.Sha256Crypt(
                Encoding.UTF8.GetBytes("Hello world!"),
                Encoding.ASCII.GetBytes("saltstring"),
                5000);
            Assert.Equal("5B8vYYiY.CVt1RlTTf8KbXBH3hsxY/GNooZaBBGWEc5", Encoding.ASCII.GetString(hash));
        }
    }
}
