#nullable disable
using System;
using System.Data.Common;
using System.IO;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Xunit;

namespace Jofrantoba.Go.Adapters.Tests
{
    /// <summary>Politica y cadenas de conexion por motor. Paridad con PoliticaTransporteTest y BordeBdOracleTest.</summary>
    public class TransporteTests
    {
        private const string Secreto = "a;b='c\"d";

        private static DbConnectionStringBuilder Cadena(string motor, ModoTransporte modo, MaterialTlsBd material) =>
            new()
            {
                ConnectionString = BordeBd.Cadena(
                    new Descriptor("d", "empresa-a", "lectura", motor, "srv", 1234, "appdb", "X", "ref"),
                    "usr", Secreto, modo, material)
            };

        [Fact]
        public void Nace_segura_y_el_opt_out_es_por_canal()
        {
            var s = PoliticaTransporte.Segura();
            Assert.Equal(new PoliticaTransporte(ModoTransporte.Tls, ModoTransporte.Tls, ModoTransporte.Tls), s);
            Assert.Equal(s with { Bd = ModoTransporte.Plano }, s.SinTlsBd());
            Assert.Equal(s with { Valkey = ModoTransporte.Plano }, s.SinTlsValkey());
            Assert.Equal(s with { OpenBao = ModoTransporte.Plano }, s.SinTlsOpenBao());
            Assert.Equal(PoliticaTransporte.EnClaro(), s.SinTlsBd().SinTlsValkey().SinTlsOpenBao());
        }

        [Theory]
        [InlineData("POSTGRESQL", "SSL Mode", "Disable")]
        [InlineData("MYSQL", "SSL Mode", "None")]
        [InlineData("SQLSERVER", "Encrypt", "False")]
        [InlineData("ORACLE", "Data Source", "//srv:1234/appdb")]
        public void En_claro_apaga_el_tls_de_forma_explicita(string motor, string clave, string valor)
        {
            var cs = Cadena(motor, ModoTransporte.Plano, null);
            Assert.Equal(valor, cs[clave]);
            Assert.Equal("False", cs["Pooling"]);
            Assert.Equal(Secreto, cs["Password"]); // un secreto con ; o comillas no inyecta opciones
        }

        [Fact]
        public void Con_tls_verifica_cadena_y_nombre()
        {
            var pg = Cadena("POSTGRESQL", ModoTransporte.Tls, MaterialTlsBd.Postgres("ca.pem"));
            Assert.Equal("VerifyFull", pg["SSL Mode"]);
            Assert.Equal(Path.GetFullPath("ca.pem"), pg["Root Certificate"]);

            var my = Cadena("MYSQL", ModoTransporte.Tls, MaterialTlsBd.MySql("ca.pem"));
            Assert.Equal("VerifyFull", my["SSL Mode"]);
            Assert.Equal(Path.GetFullPath("ca.pem"), my["SSL CA"]);

            var ms = Cadena("SQLSERVER", ModoTransporte.Tls, MaterialTlsBd.SqlServer("bd.empresa"));
            Assert.Equal("Strict", ms["Encrypt"]);
            Assert.Equal("bd.empresa", ms["Host Name In Certificate"]);
            Assert.False(ms.ContainsKey("Trust Server Certificate"));

            Assert.Equal("tcps://srv:1234/appdb",
                Cadena("ORACLE", ModoTransporte.Tls, MaterialTlsBd.Oracle())["Data Source"]);
        }

        [Theory]
        [InlineData("POSTGRESQL")]
        [InlineData("MYSQL")]
        [InlineData("SQLSERVER")]
        [InlineData("ORACLE")]
        public void Tls_sin_material_falla(string motor) =>
            Assert.Throws<ArgumentException>(() => Cadena(motor, ModoTransporte.Tls, null));

        [Fact]
        public void Tls_con_material_de_otro_motor_o_motor_desconocido_falla()
        {
            Assert.Throws<ArgumentException>(() =>
                Cadena("POSTGRESQL", ModoTransporte.Tls, MaterialTlsBd.SqlServer("bd")));
            Assert.Throws<ArgumentException>(() =>
                Cadena("SQLSERVER", ModoTransporte.Tls, MaterialTlsBd.Postgres("ca.pem")));
            Assert.Throws<ArgumentException>(() => Cadena("DB2", ModoTransporte.Plano, null));
            Assert.Throws<ArgumentException>(() => BordeBd.Abridor((_, _) => new FakeConexion(), ModoTransporte.Tls, null));
        }

        [Fact]
        public void Cada_base_lleva_su_propio_transporte()
        {
            var cadenas = new System.Collections.Generic.List<string>();
            AbridorConexionFisica abrir = BordeBd.Abridor((_, cadena) => { cadenas.Add(cadena); return new FakeConexion(); },
                d => d.Fuente == "rrhh" ? new TransporteBd(ModoTransporte.Tls, MaterialTlsBd.MySql("ca.pem"))
                    : new TransporteBd(ModoTransporte.Plano, null));
            abrir(new Descriptor("1", "e", "r", "POSTGRESQL", "h", 1, "b", "SET_ROLE", "x", "ventas"), "u", "s");
            abrir(new Descriptor("2", "e", "r", "MYSQL", "h", 1, "b", "SET_ROLE", "x", "rrhh"), "u", "s");
            Assert.Contains("SSL Mode=Disable", cadenas[0], StringComparison.OrdinalIgnoreCase);
            Assert.Contains("SSL Mode=VerifyFull", cadenas[1], StringComparison.OrdinalIgnoreCase);
        }

        [Fact]
        public void Valkey_y_openbao_con_tls_sin_ca_fallan_antes_de_conectar()
        {
            Assert.Throws<ArgumentException>(() => BordeValkey.Crear("srv", 1, ModoTransporte.Tls, null));
            Assert.Throws<ArgumentException>(() => BordeOpenBao.Crear("srv", 1, "t", ModoTransporte.Tls, null, null));
        }

        [Fact]
        public void Solo_la_primera_apertura_correcta_va_a_solas()
        {
            var puerta = new PrimeraASolas(TimeSpan.FromSeconds(10));
            Assert.Throws<InvalidOperationException>(() => puerta.Ejecutar(() => throw new InvalidOperationException("BD caida")));

            int dentro = 0, hechas = 0;
            bool cruce = false;
            void Abrir()
            {
                bool primera = System.Threading.Volatile.Read(ref hechas) == 0;
                if (System.Threading.Interlocked.Increment(ref dentro) > 1 && primera) cruce = true;
                System.Threading.Thread.Sleep(50);
                System.Threading.Interlocked.Increment(ref hechas);
                System.Threading.Interlocked.Decrement(ref dentro);
            }
            var hilos = new System.Threading.Thread[6];
            for (int i = 0; i < hilos.Length; i++) { hilos[i] = new System.Threading.Thread(() => puerta.Ejecutar(Abrir)); hilos[i].Start(); }
            foreach (var h in hilos) h.Join();
            Assert.False(cruce);
            Assert.Equal(6, hechas);

            // Ya abierta la primera, las demas no hacen fila: estas dos solo terminan si coinciden dentro.
            using var juntas = new System.Threading.Barrier(2);
            bool a = false, b = false;
            var t = new System.Threading.Thread(() => puerta.Ejecutar(() => a = juntas.SignalAndWait(5000)));
            t.Start();
            puerta.Ejecutar(() => b = juntas.SignalAndWait(5000));
            t.Join();
            Assert.True(a && b);
        }

        [Fact]
        public void Si_la_primera_no_termina_las_demas_siguen_tras_la_paciencia()
        {
            var puerta = new PrimeraASolas(TimeSpan.FromMilliseconds(100));
            using var suelta = new System.Threading.ManualResetEventSlim();
            using var dentro = new System.Threading.ManualResetEventSlim();
            var t = new System.Threading.Thread(() => puerta.Ejecutar(() => { dentro.Set(); suelta.Wait(); }));
            t.Start();
            dentro.Wait();
            bool paso = false;
            puerta.Ejecutar(() => paso = true);
            Assert.True(paso);
            suelta.Set();
            t.Join();
        }
    }
}
