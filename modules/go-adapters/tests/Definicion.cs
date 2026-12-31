using System;
using System.Text;
using Jofrantoba.Go.Adapters.Definicion;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Xunit;

namespace Jofrantoba.Go.Adapters.Tests
{
    public class DefinicionTests
    {
        // El mismo vector que FormatoDefinicionTest de Java.
        private const string Vector = "000000000000000000000000001e676f3a656d70726573612d613a706f6f6c3a727268683a6c6563747572614cbb11950b3e74f5b614e18e6acfd7ca88577eb408b5fd6c2aa49b63d49adf748f9f090865265b3bcd54b2451acbd960e614df06a1058ddc9d6c74a73e4d9169f35222f5c11826020b33ea16df543e4c333b8fe2bd5dd337319d90";
        private const string Clave = "go:empresa-a:pool:rrhh:lectura";
        private static readonly byte[] K = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");
        private static readonly DefinicionPool P = new(new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL",
            "bd.lab", 5432, "ventas_ñ", "SET_ROLE", "rol-a", "rrhh"), 7);

        [Fact]
        public void Sella_igual_que_java_y_vuelve_a_leerse()
        {
            byte[] raw = RepositorioDefinicionPoolValkey.Sellar(K, Clave, new byte[12], RepositorioDefinicionPoolValkey.ATexto(P));
            Assert.Equal(Vector, Convert.ToHexString(raw).ToLowerInvariant());
            Assert.Equal(P, RepositorioDefinicionPoolValkey.DeTexto(RepositorioDefinicionPoolValkey.Abrir(K, Clave, raw)));
        }

        [Fact]
        public void Un_valor_copiado_de_otra_empresa_no_abre() =>
            Assert.ThrowsAny<Exception>(() =>
                RepositorioDefinicionPoolValkey.Abrir(K, "go:empresa-b:pool:rrhh:lectura", Convert.FromHexString(Vector)));

        private sealed class SinLimite : IRepositorioDefinicionPool
        {
            public DefinicionPool? Definicion(string empresa, string fuente, string rol) => null;
            public long? LimiteConexiones(string empresa, string fuente) => null;
        }

        [Fact]
        public void Sin_limite_definido_no_se_abre() =>
            Assert.Throws<InvalidOperationException>(() => new LimitesDefinidos(new SinLimite()).De("empresa-a"));
    }
}
