#nullable disable
using System;
using System.Collections.Generic;
using System.Threading;
using Jofrantoba.Go.Adapters.Cache;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Xunit;

namespace Jofrantoba.Go.Adapters.Tests
{
    /// <summary>T4 - Cache local de concesiones. Paridad con CacheConcesionTest de Java.</summary>
    public class CacheTests
    {
        private sealed class Almacen : IRegistroConcesion
        {
            private readonly Dictionary<string, Concesion> _d = new();
            public int Resoluciones;
            public Action TrasLeer = () => { };
            public void Guardar(Concesion c, string t, TimeSpan ttl) => _d[t] = c;
            public Concesion Resolver(string t)
            {
                Resoluciones++;
                Concesion c = _d.GetValueOrDefault(t);
                TrasLeer();
                return c;
            }
            public void Revocar(string t) => _d.Remove(t);
        }

        private static Concesion C(TimeSpan vigencia)
        {
            var n = DateTimeOffset.UtcNow;
            return new Concesion("c-1", "empresa-a", "lectura", "ana", n, n + vigencia);
        }

        private readonly Almacen _almacen = new();

        private RegistroConcesionCache Cache(TimeSpan? maximo = null) => new(_almacen, maximo ?? TimeSpan.FromMinutes(5));

        [Fact]
        public void Guardar_escribe_a_traves_y_el_acierto_evita_el_almacen()
        {
            using var cache = Cache();
            cache.Guardar(C(TimeSpan.FromMinutes(30)), "t", TimeSpan.FromMinutes(30));
            Assert.NotNull(cache.Resolver("t"));
            Assert.NotNull(cache.Resolver("t"));
            Assert.Equal(0, _almacen.Resoluciones);
            Assert.True(cache.Estadisticas().TotalHits >= 2);
        }

        [Fact]
        public void Un_fallo_carga_del_almacen_y_luego_acierta()
        {
            using var cache = Cache();
            _almacen.Guardar(C(TimeSpan.FromMinutes(30)), "t", TimeSpan.Zero);
            Assert.NotNull(cache.Resolver("t"));
            Assert.NotNull(cache.Resolver("t"));
            Assert.Equal(1, _almacen.Resoluciones);
            Assert.Equal(1, cache.Estadisticas().TotalMisses);
        }

        [Fact]
        public void Revocar_invalida()
        {
            using var cache = Cache();
            cache.Guardar(C(TimeSpan.FromMinutes(30)), "t", TimeSpan.FromMinutes(30));
            cache.Revocar("t");
            Assert.Null(cache.Resolver("t"));
        }

        [Fact]
        public void No_guarda_lo_leido_justo_antes_de_una_revocacion()
        {
            using var cache = Cache();
            _almacen.Guardar(C(TimeSpan.FromMinutes(30)), "t", TimeSpan.Zero);
            _almacen.TrasLeer = () => { _almacen.TrasLeer = () => { }; cache.Revocar("t"); };
            cache.Resolver("t"); // leyo la concesion; en ese instante se revoco
            Assert.Null(cache.Resolver("t"));
        }

        [Fact]
        public void Nunca_sirve_una_concesion_vencida()
        {
            using var cache = Cache();
            cache.Guardar(C(TimeSpan.FromMilliseconds(200)), "t", TimeSpan.FromMinutes(30));
            Assert.NotNull(cache.Resolver("t"));
            _almacen.Revocar("t"); // solo la cache podria responder
            Thread.Sleep(350);
            Assert.Null(cache.Resolver("t"));
        }

        [Fact]
        public void El_maximo_acota_la_vigencia()
        {
            using var cache = Cache(TimeSpan.FromMilliseconds(150));
            cache.Guardar(C(TimeSpan.FromMinutes(30)), "t", TimeSpan.FromMinutes(30));
            Thread.Sleep(300);
            Assert.NotNull(cache.Resolver("t"));
            Assert.Equal(1, _almacen.Resoluciones);
        }
    }
}
