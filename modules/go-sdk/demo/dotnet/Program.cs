using System;
using System.Data.Common;
using System.Text;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Jofrantoba.Go.Sdk;
using Npgsql;
using Testcontainers.PostgreSql;

// App consumidora del SDK (como lo haria un tercero): cablea una vez y usa ClienteGo.
// Demuestra el flujo rector contra PostgreSQL real; exit 0 si todo cumple, 1 si no.

static void Comprobar(bool ok, string que)
{
    Console.WriteLine($"  [{(ok ? "OK" : "FALLO")}] {que}");
    if (!ok)
    {
        throw new Exception("Comprobacion fallida: " + que);
    }
}

static string? Escalar(DbConnection cx, string sql)
{
    using DbCommand cmd = cx.CreateCommand();
    cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
    object? v = cmd.ExecuteScalar();
    return v is null or DBNull ? null : v.ToString();
}

var kIndex = Encoding.UTF8.GetBytes("indice-lab-32-bytes-xxxxxxxxxxxx");
var kSeal = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");
var kAudit = Encoding.UTF8.GetBytes("clave-cadena-lab-32-bytes-xxxxxx");

Console.WriteLine("== Consumidor .NET del SDK go-sdk (Jofrantoba.Go.Sdk) ==");
await using var pg = new PostgreSqlBuilder()
    .WithImage("postgres:16-alpine")
    .WithDatabase("appdb").WithUsername("postgres").WithPassword("postgres")
    .Build();
Console.WriteLine("Arrancando PostgreSQL (Testcontainers)...");
await pg.StartAsync();

// --- Cableado del host (composicion raiz). El SDK no impone infraestructura. ---
var registro = new RegistroConcesionCifradoEnMemoria(kIndex, kSeal);
var revocaciones = new ListaRevocacionEnMemoria();
var concesiones = new ProcesoConcesion(registro, revocaciones);

var descriptor = new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL",
    pg.Hostname, pg.GetMappedPublicPort(5432), "appdb", "SET_ROLE", "static");
AbridorConexionFisica abridor = (d, usuario, secreto) =>
{
    var cx = new NpgsqlConnection(
        $"Host={d.Host};Port={d.Puerto};Database={d.BaseDatos};Username={usuario};Password={secreto}");
    cx.Open();
    return cx;
};
IProveedorCredencial proveedor = new ProveedorEstatico();
using var pool = new FuenteDatosMultiTenantPool(
    new RepoFijo(descriptor), proveedor, new PropagadorIdentidadPostgres(), 5, abridor);

var pub = new PublicadorAuditoriaEnMemoria();
var auditoria = new ProcesoAuditoria(pub, kAudit);
var politica = new RepositorioPoliticaEnMemoria().Define("empresa-a", "lectura", "SELECT");

ClienteGo cliente = ClienteGo.Crear()
    .Concesiones(concesiones)
    .Fuente(pool)
    .Auditoria(auditoria)
    .Autorizador(new AutorizarOperacion(politica, auditoria))
    .Revocador(new RevocarAcceso(revocaciones))
    .Construir();

// --- Uso del SDK: abrir sesion y operar sin ver secretos ---
Console.WriteLine("\nabrirSesion(empresa-a, lectura, ana@empresa-a) ...");
string token;
using (SesionGo s = cliente.AbrirSesion("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(15)))
{
    token = s.Token;
    Console.WriteLine($"  token opaco: {s.Token[..8]}... (no es la llave; no viaja en claro)");
    Comprobar(Escalar(s.Conexion, "SELECT 1") == "1", "conexion real operativa (SELECT 1)");
    Comprobar(Escalar(s.Conexion, "SELECT current_setting('go.usuario_final', true)") == "ana@empresa-a",
        "identidad del usuario final propagada (current_setting)");
    Comprobar(s.Permite("SELECT"), "autorizacion: permite SELECT");
    Comprobar(!s.Permite("DROP"), "autorizacion default-deny: niega DROP");
    s.Auditar("SELECT", "t_demo");
    Comprobar(!registro.AlgunBlobContieneTexto("ana@empresa-a"), "GO-01: usuario NO esta en claro en el registro");
    Comprobar(!registro.AlgunBlobContieneTexto(token), "GO-01: token NO esta en claro en el registro");
}

Comprobar(pub.Eventos()[0].Accion == "ABRIR_SESION", "auditoria: primer evento ABRIR_SESION");
Comprobar(pub.Eventos()[^1].Accion == "CERRAR_SESION", "auditoria: ultimo evento CERRAR_SESION (al cerrar la sesion)");
Comprobar(ProcesoAuditoria.VerificarCadena(kAudit, pub.Eventos()), "auditoria: cadena HMAC integra");

Console.WriteLine("\nrevocarUsuario(empresa-a, ana@empresa-a) ...");
Comprobar(cliente.Resolver(token) is not null, "token resoluble antes de revocar");
cliente.RevocarUsuario("empresa-a", "ana@empresa-a");
Comprobar(cliente.Resolver(token) is null, "kill switch: token deja de resolver (fail-closed)");

Console.WriteLine("\n== DEMO .NET: OK ==");
return 0;

sealed class ProveedorEstatico : IProveedorCredencial
{
    public CredencialEfimera Obtener(Descriptor d) =>
        new("postgres", "postgres".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
}

sealed class RepoFijo : IRepositorioDescriptor
{
    private readonly Descriptor _d;
    public RepoFijo(Descriptor d) { _d = d; }
    public Descriptor? Buscar(string empresa, string rol) => _d;
}
