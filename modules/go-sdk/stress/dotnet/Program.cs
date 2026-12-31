using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data;
using System.Data.Common;
using System.Diagnostics;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Jofrantoba.Go.Sdk;
using Npgsql;
using Testcontainers.PostgreSql;

// Arnes de carga: SDK (ClienteGo) -> pool real -> identidad -> PostgreSQL real, con
// transacciones de ~1 MiB (escribe 1 MiB + lee 1 MiB) bajo concurrencia. Mide throughput
// y latencias (p50/p95/p99) y verifica aislamiento de identidad bajo carga.
//
// Config por variables de entorno (con defaults):
//   STRESS_WORKERS, STRESS_POOL, STRESS_SECONDS, STRESS_WARMUP, STRESS_PAYLOAD_KB

static int Env(string k, int def) =>
    int.TryParse(Environment.GetEnvironmentVariable(k), out int v) && v > 0 ? v : def;

int workers = Env("STRESS_WORKERS", 32);
int poolMax = Env("STRESS_POOL", 16);
int seconds = Env("STRESS_SECONDS", 15);
int warmup = Env("STRESS_WARMUP", 3);
int payloadBytes = Env("STRESS_PAYLOAD_KB", 1024) * 1024;

Console.WriteLine("== Stress/carga del SDK go-sdk sobre PostgreSQL real ==");
Console.WriteLine($"workers={workers}  pool={poolMax}  medicion={seconds}s (warmup={warmup}s)  payload={payloadBytes / 1024.0 / 1024.0:0.00} MiB/tx (escribe+lee)");

var kIndex = Encoding.UTF8.GetBytes("indice-lab-32-bytes-xxxxxxxxxxxx");
var kSeal = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");

await using var pg = new PostgreSqlBuilder()
    .WithImage("postgres:16-alpine")
    .WithDatabase("appdb").WithUsername("postgres").WithPassword("postgres")
    .Build();
Console.WriteLine("Arrancando PostgreSQL (Testcontainers)...");
await pg.StartAsync();

// Esquema: una fila por worker; datos bytea sin compresion (I/O real de 1 MiB).
await using (var cx0 = new NpgsqlConnection(pg.GetConnectionString()))
{
    await cx0.OpenAsync();
    await using (var cmd = cx0.CreateCommand())
    {
        cmd.CommandText = "CREATE TABLE carga (id int primary key, quien text, datos bytea); " +
                          "ALTER TABLE carga ALTER COLUMN datos SET STORAGE EXTERNAL;";
        await cmd.ExecuteNonQueryAsync();
    }
    for (int i = 0; i < workers; i++)
    {
        await using var ins = cx0.CreateCommand();
        ins.CommandText = "INSERT INTO carga (id, quien, datos) VALUES (@id, '', '\\x00')";
        ins.Parameters.AddWithValue("id", i);
        await ins.ExecuteNonQueryAsync();
    }
}

// Payload aleatorio compartido (incompresible -> I/O real).
var payload = RandomNumberGenerator.GetBytes(payloadBytes);

// --- Cableado del host: SDK con pool real (sin auditoria: medimos el camino de datos). ---
var registro = new RegistroConcesionCifradoEnMemoria(kIndex, kSeal);
var concesiones = new ProcesoConcesion(registro);
var descriptor = new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL",
    pg.Hostname, pg.GetMappedPublicPort(5432), "appdb", "SET_ROLE", "static");
AbridorConexionFisica abridor = (d, usuario, secreto) =>
{
    // Pooling=false: el unico pool es el de GO (medimos el pool de GO, no el de Npgsql).
    var cx = new NpgsqlConnection(
        $"Host={d.Host};Port={d.Puerto};Database={d.BaseDatos};Username={usuario};Password={secreto};Pooling=false");
    cx.Open();
    return cx;
};
using var pool = new FuenteDatosMultiTenantPool(
    new RepoFijo(descriptor), new ProveedorEstatico(), new PropagadorIdentidadPostgres(), poolMax, abridor);
ClienteGo cliente = ClienteGo.Crear().Concesiones(concesiones).Fuente(pool).Construir();

// --- Carga ---
var swGlobal = Stopwatch.StartNew();
TimeSpan finWarmup = TimeSpan.FromSeconds(warmup);
TimeSpan fin = TimeSpan.FromSeconds(warmup + seconds);
long errores = 0;
long identidadesMal = 0;
var latencias = new ConcurrentBag<double[]>();

var tareas = new Task[workers];
for (int w = 0; w < workers; w++)
{
    int id = w;
    string usuario = $"user{id}@empresa-a";
    tareas[w] = Task.Run(() =>
    {
        var locales = new List<double>(4096);
        var swTx = new Stopwatch();
        while (swGlobal.Elapsed < fin)
        {
            bool medir = swGlobal.Elapsed >= finWarmup;
            swTx.Restart();
            try
            {
                using SesionGo s = cliente.AbrirSesion("empresa-a", "lectura", usuario, TimeSpan.FromMinutes(5));
                DbConnection cx = s.Conexion;
                using DbTransaction tx = cx.BeginTransaction();

                using (DbCommand up = cx.CreateCommand())
                {
                    up.Transaction = tx;
                    up.CommandText = "UPDATE carga SET datos=@p, quien=current_setting('go.usuario_final', true) WHERE id=@id";
                    var pp = up.CreateParameter(); pp.ParameterName = "p"; pp.Value = payload; up.Parameters.Add(pp);
                    var pi = up.CreateParameter(); pi.ParameterName = "id"; pi.Value = id; up.Parameters.Add(pi);
                    up.ExecuteNonQuery();
                }

                int leidos;
                string quien;
                using (DbCommand sel = cx.CreateCommand())
                {
                    sel.Transaction = tx;
                    sel.CommandText = "SELECT datos, quien FROM carga WHERE id=@id";
                    var pi = sel.CreateParameter(); pi.ParameterName = "id"; pi.Value = id; sel.Parameters.Add(pi);
                    using DbDataReader rd = sel.ExecuteReader();
                    rd.Read();
                    leidos = ((byte[])rd.GetValue(0)).Length; // transfiere el 1 MiB de vuelta
                    quien = rd.GetString(1);
                }
                tx.Commit();

                if (leidos != payloadBytes || quien != usuario)
                {
                    Interlocked.Increment(ref identidadesMal); // identidad cruzada o payload truncado
                }
            }
            catch
            {
                Interlocked.Increment(ref errores);
            }
            swTx.Stop();
            if (medir)
            {
                locales.Add(swTx.Elapsed.TotalMilliseconds);
            }
        }
        latencias.Add(locales.ToArray());
    });
}

await Task.WhenAll(tareas);
swGlobal.Stop();

// --- Reporte ---
double[] todas = latencias.SelectMany(a => a).OrderBy(x => x).ToArray();
long n = todas.LongLength;
double segReales = seconds;
double tps = n / segReales;
double mibPorTx = payloadBytes * 2.0 / 1024 / 1024; // escribe + lee
double mibs = tps * mibPorTx;

static double Pct(double[] ord, double p) =>
    ord.Length == 0 ? 0 : ord[(int)Math.Min(ord.Length - 1, Math.Floor(p / 100.0 * ord.Length))];

Console.WriteLine("\n== Resultados ==");
Console.WriteLine($"  transacciones medidas : {n}");
Console.WriteLine($"  errores               : {errores}");
Console.WriteLine($"  identidad incorrecta  : {identidadesMal}  (0 = aislamiento perfecto bajo carga)");
Console.WriteLine($"  throughput            : {tps:0.0} tx/s  ·  {mibs:0.0} MiB/s (1 MiB escrito + 1 MiB leido por tx)");
Console.WriteLine($"  latencia p50          : {Pct(todas, 50):0.0} ms");
Console.WriteLine($"  latencia p95          : {Pct(todas, 95):0.0} ms");
Console.WriteLine($"  latencia p99          : {Pct(todas, 99):0.0} ms");
Console.WriteLine($"  latencia max          : {(todas.Length > 0 ? todas[^1] : 0):0.0} ms");
Console.WriteLine($"  latencia media        : {(n > 0 ? todas.Average() : 0):0.0} ms");
Console.WriteLine(identidadesMal == 0 && errores == 0 ? "\n== OK: sin errores y aislamiento de identidad perfecto ==" : "\n== ATENCION: revisar errores/identidad ==");
return identidadesMal == 0 && errores == 0 ? 0 : 1;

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
