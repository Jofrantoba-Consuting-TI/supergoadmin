using System;
using System.Threading;
using Jofrantoba.Go.Adapters.Cupo;
using Xunit;

namespace Jofrantoba.Go.Adapters.Tests
{
    /// <summary>Contrato comun a las dos implementaciones del cupo (memoria y Valkey), igual que en Java.</summary>
    internal static class ReglasCupo
    {
        public static void RespetaElLimiteYLibera(IControlCupos c, string e, int graciaMs)
        {
            Assert.True(c.Adquirir(e, "a", "1"));
            Assert.True(c.Adquirir(e, "a", "2"));
            Assert.True(c.Adquirir(e, "b", "3"));
            Assert.False(c.Adquirir(e, "b", "4"));
            Assert.True(c.Adquirir(e + "-otra", "a", "5")); // cada empresa tiene su cupo
            Assert.Equal(3, c.EnUso(e));
            c.Liberar(e, "a", "1");
            Thread.Sleep(graciaMs);
            Assert.Equal(2, c.EnUso(e));
            c.Liberar(e, "a", "1");
            Assert.Equal(2, c.EnUso(e)); // idempotente
            Assert.True(c.Adquirir(e, "b", "4"));
        }

        public static void ReparteEntreParticipantes(IControlCupos c, string e)
        {
            for (int i = 0; i < 4; i++)
            {
                Assert.True(c.Adquirir(e, "a", "a" + i));
            }
            Assert.False(c.Ceder(e, "a", "a0", true, true)); // nadie espera
            Assert.False(c.Adquirir(e, "b", "b0"));
            Assert.True(c.Renovar(e, "a", Array.Empty<string>()));
            Assert.True(c.Ceder(e, "a", "a0", false, false));  // a tiene 4 y b ninguna
            Assert.False(c.Ceder(e, "a", "a1", false, false)); // para un solo lugar basta con una
            Assert.Equal(4, c.EnUso(e)); // cuenta hasta que se cierra
            c.Liberar(e, "a", "a0");
            Thread.Sleep(250);
            Assert.True(c.Adquirir(e, "b", "b1"));
            Assert.False(c.Adquirir(e, "a", "a4"));
            Assert.False(c.Ceder(e, "b", "b1", false, false)); // b tiene menos que a
            Assert.True(c.Ceder(e, "b", "b1", true, false));   // salvo que este ociosa
        }
    }
}
