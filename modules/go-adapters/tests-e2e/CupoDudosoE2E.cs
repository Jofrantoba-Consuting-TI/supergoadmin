using System;
using System.Data.Common;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Npgsql;
using StackExchange.Redis;
using Xunit;
using Xunit.Abstractions;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>
    /// Auditoria P0-01 y P0-02: el lugar no se libera si la sesion puede seguir en PostgreSQL. En todos los casos el
    /// limite es 1 y manda lo que se ve en el servidor. Paridad con CupoDudosoTest de Java.
    /// </summary>
    public sealed class CupoDudosoE2E : IClassFixture<BaseConciliador>
    {
        private readonly BaseConciliador _b;
        private readonly ITestOutputHelper _salida;

        public CupoDudosoE2E(BaseConciliador b, ITestOutputHelper salida)
        {
            _b = b;
            _salida = salida;
            Esperar(() => Abiertas() == 0);
            b.Valkey.Execute("FLUSHALL");
            b.Valkey.StringSet("go:cupos:epoca", "0"); // libro nuevo: ninguna replica tiene conexiones
        }

        private long Abiertas() => (long)_b.Sql("select count(*) from pg_stat_activity where usename = 'app'")!;

        private static void Esperar(Func<bool> que) => Assert.True(SpinWait.SpinUntil(() => { Thread.Sleep(50); return que(); }, 15_000));

        private static ControlCuposValkey Control(IDatabase v) =>
            new ControlCuposValkey(v, 1, "go:", TimeSpan.FromSeconds(1)).ReteniendoInciertos();

        private sealed class Repo : IRepositorioDescriptor
        {
            private readonly int _puerto;
            public Repo(int puerto) { _puerto = puerto; }
            public Descriptor? Buscar(string e, string r) => new("d", e, r, "POSTGRESQL", "127.0.0.1", _puerto, "postgres", "SET_ROLE", "x");
        }

        private sealed class Proveedor : IProveedorCredencial
        {
            public CredencialEfimera Obtener(Descriptor d) => new("app", "app".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
        }

        private static FuenteDatosMultiTenantPool Replica(IDatabase v, int puerto) => new(new Repo(puerto), new Proveedor(),
            new PropagadorIdentidadPostgres(), 5, BordeBd.Abridor((_, cs) => new NpgsqlConnection(cs), ModoTransporte.Plano, null), null,
            new OpcionesCupo(Control(v), TimeSpan.FromMilliseconds(1500)));

        private static DbConnection Abrir(FuenteDatosMultiTenantPool f) =>
            f.GetConnection(new Concesion("c", "e", "lectura", "ana", DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddMinutes(15)));

        private ConciliadorCupos Conciliador(int puerto) =>
            new(Control(_b.Valkey), new Repo(puerto), new TerminadorSesionesAdoNet(_ => _b.Admin()));

        /// <summary>Otra replica sana pide una conexion: no debe conseguirla mientras la primera sesion siga en el servidor.</summary>
        private void NadieMasEntra(string caso)
        {
            using FuenteDatosMultiTenantPool otra = Replica(_b.Valkey, _b.Puerto);
            DbConnection? c = null;
            Exception? e = Record.Exception(() => { c = Abrir(otra); });
            long n = Abiertas();
            _salida.WriteLine($"[GO-DUDA] {caso}: sesiones en PostgreSQL con limite 1: {n}");
            c?.Dispose();
            Assert.Equal(1, n);
            Assert.IsType<CupoAgotadoException>(e);
        }

        [Fact]
        public void Cierre_con_la_red_cortada()
        {
            using var red = new Red(_b.Puerto);
            FuenteDatosMultiTenantPool f = Replica(_b.Valkey, red.Puerto);
            Abrir(f).Dispose();
            Assert.Equal(1, Abiertas());
            red.Muda = true;
            f.Dispose();
            NadieMasEntra("cierre con la red cortada");
            red.CortarServidor();
            Esperar(() => Abiertas() == 0);
            Esperar(() => Conciliador(red.Puerto).Conciliar().Liberados == 1);
            using FuenteDatosMultiTenantPool otra = Replica(_b.Valkey, _b.Puerto);
            Abrir(otra).Dispose();
        }

        [Fact]
        public void Apertura_que_se_corta_cuando_el_servidor_ya_la_acepto()
        {
            using var red = new Red(_b.Puerto);
            // AuthenticationOk: 'R', longitud 8, codigo 0.
            red.CortarAnte = b => Encoding.Latin1.GetString(b).Contains("R\0\0\0\b\0\0\0\0", StringComparison.Ordinal);
            FuenteDatosMultiTenantPool f = Replica(_b.Valkey, red.Puerto);
            Assert.ThrowsAny<Exception>(() => Abrir(f));
            f.Dispose();
            Assert.True(red.Corto);
            Assert.Equal(1, Abiertas()); // la sesion existe aunque la replica recibio un error
            NadieMasEntra("apertura cortada");
        }

        [Fact]
        public async Task Apertura_que_llega_tarde_cuando_su_lugar_ya_es_de_otra()
        {
            using var red = new Red(_b.Puerto);
            using FuenteDatosMultiTenantPool otra = Replica(_b.Valkey, _b.Puerto);
            using var redValkey = new Red(int.Parse(_b.Valkey.Multiplexer.GetEndPoints()[0].ToString()!.Split(':')[^1]));
            using ConnectionMultiplexer mux = await ConnectionMultiplexer.ConnectAsync(
                $"127.0.0.1:{redValkey.Puerto},syncTimeout=1000,connectTimeout=8000");
            using FuenteDatosMultiTenantPool lenta = Replica(mux.GetDatabase(), red.Puerto);
            red.Detenida = true;
            Task<object> tarde = Task.Run<object>(() => { try { return Abrir(lenta); } catch (Exception e) { return e; } });
            Esperar(() => _b.Valkey.HashLength("go:e:cupo:sesiones") == 1);
            redValkey.Muda = true; // como si el proceso se hubiera congelado: ni renueva ni se entera
            Thread.Sleep(1300);
            ConciliadorCupos conciliador = Conciliador(red.Puerto);
            conciliador.Conciliar();
            Assert.Equal(1, conciliador.Conciliar().Liberados); // comprobado dos veces: no habia sesion
            using DbConnection c = Abrir(otra);
            redValkey.Muda = false;
            red.Detenida = false;
            object r = await tarde;
            long n = Abiertas();
            _salida.WriteLine($"[GO-DUDA] apertura tardia: sesiones en PostgreSQL con limite 1: {n}");
            Assert.Equal(1, n);
            Assert.IsNotAssignableFrom<DbConnection>(r);
        }

        [Fact]
        public void Si_valkey_pierde_su_contenido_nadie_abre_hasta_que_las_vivas_se_anoten()
        {
            using FuenteDatosMultiTenantPool f = Replica(_b.Valkey, _b.Puerto);
            using DbConnection c = Abrir(f);
            _b.Valkey.Execute("FLUSHALL");
            NadieMasEntra("Valkey vacio");
            Esperar(() => Control(_b.Valkey).EnUso("e") == 1);
        }

        [Fact]
        public void Un_servidor_que_rechaza_la_entrada_no_gasta_lugares()
        {
            using (FuenteDatosMultiTenantPool f = Replica(_b.Valkey, 1)) // nadie escucha ahi
            {
                Assert.ThrowsAny<Exception>(() => Abrir(f));
            }
            Esperar(() => Control(_b.Valkey).EnUso("e") == 0);
        }
    }
}
