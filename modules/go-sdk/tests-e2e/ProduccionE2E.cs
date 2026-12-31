using System;
using System.Collections.Generic;
using System.Linq;
using System.Text;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Containers;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Definicion;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Adapters.Valkey;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Npgsql;
using StackExchange.Redis;
using Xunit;
using Xunit.Abstractions;

namespace Jofrantoba.Go.Sdk.E2E
{
    /// <summary>Auditoria P0-02 y P0-03: en produccion no se arranca con una proteccion apagada. Paridad con ProduccionTest de Java.</summary>
    public sealed class ProduccionE2E : IRepositorioDescriptor, IProveedorCredencial, IVerificadorIdentidad, IPublicadorAuditoria, IRevocadorCredencial, IClienteGobierno
    {
        private static readonly byte[] K = Encoding.UTF8.GetBytes("clave-lab-32-bytes-xxxxxxxxxxxxx");
        private readonly ITestOutputHelper _salida;

        public ProduccionE2E(ITestOutputHelper salida) { _salida = salida; }

        public Descriptor? Buscar(string e, string r) => new("d", e, r, "POSTGRESQL", "127.0.0.1", 1, "bd", "SET_ROLE", "x");
        public CredencialEfimera Obtener(Descriptor d) => new("app", "app".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
        public IdentidadVerificada Verificar(string t) =>
            new("ana", "e", new HashSet<string> { "lectura" }, DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddMinutes(1));
        public void Publicar(EventoAuditoria e) { }
        public void Revocar(string lease) { }
        public IReadOnlyList<Autorizacion?> Autorizar(IReadOnlyList<AmbitoAcceso> l) => l.Select(a => new Autorizacion("g", "app/api", "prod",
            a.Servicio, new HashSet<string>(), 1, DateTimeOffset.UtcNow.AddHours(1), TimeSpan.FromMinutes(1))).ToArray();

        private FuenteDatosMultiTenantPool Fuente(OpcionesRotacion? rotacion, OpcionesCupo? cupo) => new(this, this,
            new PropagadorIdentidadPostgres(), 2, BordeBd.Abridor((_, cs) => new NpgsqlConnection(cs), ModoTransporte.Plano, null), rotacion, cupo);

        [Fact]
        public void Sin_protecciones_dice_todo_lo_que_falta()
        {
            using FuenteDatosMultiTenantPool f = Fuente(null, null);
            var e = Assert.Throws<InvalidOperationException>(() => ClienteGo.Crear().Fuente(f)
                .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K)))
                .Auditoria(new ProcesoAuditoria(new PublicadorAuditoriaEnMemoria(), K)).ConstruirParaProduccion());
            _salida.WriteLine("[GO-PRODUCCION] " + e.Message);
            Assert.Equal(9, e.Message.Split('\n').Count(l => l.StartsWith("- ", StringComparison.Ordinal)));
        }

        [Fact]
        public void El_token_fijo_de_OpenBao_no_se_admite()
        {
            var fijo = new Jofrantoba.Go.Adapters.OpenBao.ProveedorCredencialOpenBao("https://openbao:8200", "token");
            using var f = new FuenteDatosMultiTenantPool(this, fijo, new PropagadorIdentidadPostgres(), 2,
                BordeBd.Abridor((_, cs) => new NpgsqlConnection(cs), ModoTransporte.Plano, null));
            var e = Assert.Throws<InvalidOperationException>(() => ClienteGo.Crear().Fuente(f)
                .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K))).ConstruirParaProduccion());
            Assert.Contains("OpenBao con token fijo", e.Message);
        }

        [Fact]
        public async Task Con_todo_arranca_pero_no_abre_una_base_sin_cifrar()
        {
            await using IContainer valkey = new ContainerBuilder().WithImage("valkey/valkey:8.1-alpine").WithPortBinding(6379, true)
                .WithWaitStrategy(Wait.ForUnixContainer().UntilCommandIsCompleted("valkey-cli", "ping")).Build();
            await valkey.StartAsync();
            using ConnectionMultiplexer mux = await ConnectionMultiplexer.ConnectAsync($"127.0.0.1:{valkey.GetMappedPublicPort(6379)}");
            IDatabase db = mux.GetDatabase();
            Task Fijar(string que, string valor) => valkey.ExecAsync(new[] { "valkey-cli", "config", "set", que, valor });

            Assert.Equal(3, new ControlCuposValkey(db, 5, "go:").ProblemasProduccion().Count);
            await Fijar("appendonly", "yes");
            await Fijar("maxmemory-policy", "allkeys-lru");
            ControlCuposValkey cupo = new ControlCuposValkey(db, new LimitesDefinidos(null!).De, "go:").ReteniendoInciertos();
            Assert.Single(cupo.ProblemasProduccion());
            await Fijar("maxmemory-policy", "noeviction");

            var revocaciones = new ListaRevocacionValkey(db, "go:");
            using FuenteDatosMultiTenantPool f = Fuente(
                OpcionesRotacion.PorDefecto(new RegistroGeneracionValkey(db, "go:"), this, "rep"), OpcionesCupo.PorDefecto(cupo));
            using ClienteGo go = ClienteGo.Crear().Fuente(f)
                .Concesiones(new ProcesoConcesion(new RegistroConcesionValkey(db, K, K, "go:"), revocaciones))
                .Auditoria(new ProcesoAuditoria(this, K)).Revocador(new RevocarAcceso(revocaciones))
                .Gobierno(this).Verificador(this)
                .ConstruirParaProduccion();
            Assert.Throws<InvalidOperationException>(() => go.AbrirSesion("e", "lectura", "ana", TimeSpan.FromMinutes(1)));
            var e = Assert.Throws<InvalidOperationException>(() => go.AbrirSesionConToken("t", "lectura", TimeSpan.FromMinutes(1)));
            Assert.Contains("sin TLS", e.Message);
        }
    }
}
