using System;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Microsoft.Extensions.Caching.Memory;

namespace Jofrantoba.Go.Adapters.Cache
{
    /// <summary>
    /// Decorador de <see cref="IRegistroConcesion"/> con <b>cache local</b> (T4 - INC-02): evita
    /// descifrar y consultar el almacen remoto en cada <c>Resolver</c>. Paridad con Java (Caffeine).
    /// <list type="bullet">
    ///   <item>cada entrada vence con la concesion, acotada por un maximo;</item>
    ///   <item><c>Guardar</c> escribe a traves y <c>Revocar</c> invalida;</item>
    ///   <item>la revocacion por usuario o empresa la comprueba Process <b>en fresco</b> tras el
    ///     acierto: aqui se guarda el dato, no la decision.</item>
    /// </list>
    /// </summary>
    public sealed class RegistroConcesionCache : IRegistroConcesion, IDisposable
    {
        private readonly IRegistroConcesion _delegado;
        private readonly TimeSpan _ttlMaximo;
        private readonly MemoryCache _cache = new(new MemoryCacheOptions { TrackStatistics = true });
        private readonly object _gate = new();
        private long _revocaciones;

        public RegistroConcesionCache(IRegistroConcesion delegado, TimeSpan ttlMaximo)
        {
            _delegado = delegado;
            _ttlMaximo = ttlMaximo;
        }

        public void Guardar(Concesion concesion, string tokenOpaco, TimeSpan ttl)
        {
            _delegado.Guardar(concesion, tokenOpaco, ttl);
            Poner(tokenOpaco, concesion);
        }

        public Concesion? Resolver(string tokenOpaco)
        {
            if (_cache.TryGetValue(tokenOpaco, out Concesion? enCache))
            {
                return enCache;
            }
            long antes;
            lock (_gate)
            {
                antes = _revocaciones;
            }
            Concesion? delAlmacen = _delegado.Resolver(tokenOpaco);
            if (delAlmacen != null)
            {
                lock (_gate)
                {
                    // Si hubo una revocacion mientras se leia, lo leido puede ser ya invalido: no se guarda.
                    if (_revocaciones == antes)
                    {
                        Poner(tokenOpaco, delAlmacen);
                    }
                }
            }
            return delAlmacen;
        }

        public void Revocar(string tokenOpaco)
        {
            _delegado.Revocar(tokenOpaco);
            lock (_gate)
            {
                _revocaciones++;
                _cache.Remove(tokenOpaco);
            }
        }

        /// <summary>Estadisticas de la cache (aciertos, fallos, entradas).</summary>
        public MemoryCacheStatistics Estadisticas() => _cache.GetCurrentStatistics()!;

        public void Dispose() => _cache.Dispose();

        private void Poner(string token, Concesion c)
        {
            TimeSpan resta = c.ExpiraEn - DateTimeOffset.UtcNow;
            TimeSpan ttl = resta < _ttlMaximo ? resta : _ttlMaximo;
            if (ttl > TimeSpan.Zero)
            {
                _cache.Set(token, c, ttl);
            }
            else
            {
                _cache.Remove(token);
            }
        }
    }
}
