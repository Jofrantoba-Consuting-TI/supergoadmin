using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Threading;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Proceso;

namespace Jofrantoba.Go.Sdk
{
    /// <summary>
    /// Lo que el plano de control autorizo a esta aplicacion, mientras siga vigente. Se renueva en segundo plano: abrir una
    /// sesion casi nunca espera a la red, y si el plano de control no responde nada se extiende.
    /// </summary>
    internal sealed class Autorizaciones
    {
        /// <summary>Lo que nadie usa deja de renovarse.</summary>
        private static readonly TimeSpan Olvido = TimeSpan.FromMinutes(10);

        private readonly IClienteGobierno _gobierno;
        // Autorizacion null es una LAPIDA de denegacion: deniega y, a la vez, impide que una respuesta allow mas vieja
        // (Gen menor) reponga el acceso. Gen ordena las respuestas por el momento en que se pidieron, no en que llegaron.
        private readonly ConcurrentDictionary<AmbitoAcceso, (Autorizacion? Autorizacion, long Desde, long Gen)> _estados = new();
        private readonly ConcurrentDictionary<AmbitoAcceso, long> _usos = new();
        // Reloj monotono de consultas: cada llamada al plano de control toma su numero antes de salir a la red.
        private long _reloj;

        public Autorizaciones(IClienteGobierno gobierno) { _gobierno = gobierno; }

        /// <exception cref="AccesoDenegadoException">el plano de control dice que no</exception>
        public Autorizacion Exigir(AmbitoAcceso a)
        {
            if (Vigente(a) is { } v)
            {
                return v;
            }
            // Devuelve lo que el plano de control respondio a ESTA consulta, no lo que quedo en el cache: otra consulta
            // concurrente mas nueva pudo dejar una lapida, pero quien pregunto antes de esa decision recibe la respuesta
            // que le correspondia; la vigilancia de sesiones hara cumplir el corte posterior.
            return Consultar(new[] { a })[0] ?? throw new AccesoDenegadoException(
                $"la aplicacion no tiene una concesion vigente para {a.Empresa}/{a.Servicio}/{a.Perfil}");
        }

        /// <summary>null = denegada (o con lapida), o vencida sin poder renovarla.</summary>
        public Autorizacion? Vigente(AmbitoAcceso a)
        {
            _usos[a] = Stopwatch.GetTimestamp();
            return _estados.TryGetValue(a, out var e) && e.Autorizacion is { } au && Stopwatch.GetElapsedTime(e.Desde) < au.Vigencia ? au : null;
        }

        public void Renovar()
        {
            foreach (KeyValuePair<AmbitoAcceso, long> u in _usos)
            {
                if (Stopwatch.GetElapsedTime(u.Value) > Olvido && _usos.TryRemove(u))
                {
                    _estados.TryRemove(u.Key, out _);
                }
            }
            AmbitoAcceso[] l = _estados.Keys.ToArray();
            if (l.Length == 0)
            {
                return;
            }
            try
            {
                Consultar(l);
            }
            catch (Exception e) // cada una sirve hasta su vencimiento, no mas
            {
                Trace.TraceWarning("no se pudo renovar la autorizacion de la aplicacion: " + e.Message);
            }
        }

        private IReadOnlyList<Autorizacion?> Consultar(AmbitoAcceso[] l)
        {
            long gen = Interlocked.Increment(ref _reloj); // numero de esta consulta, tomado antes de salir a la red
            long antes = Stopwatch.GetTimestamp(); // la vigencia se cuenta desde que se pregunta, con el reloj de aqui
            IReadOnlyList<Autorizacion?> r = _gobierno.Autorizar(l);
            for (int i = 0; i < l.Length; i++)
            {
                (Autorizacion? Autorizacion, long Desde, long Gen) propuesto = (r[i], antes, gen);
                // Solo prevalece la respuesta de la consulta mas reciente: una que se pidio antes (Gen menor) nunca pisa
                // a otra mas nueva, aunque llegue despues. La denegacion deja lapida en vez de borrar.
                _estados.AddOrUpdate(l[i], propuesto, (_, viejo) => propuesto.Gen > viejo.Gen ? propuesto : viejo);
            }
            return r;
        }
    }
}
