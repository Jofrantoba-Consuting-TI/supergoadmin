using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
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
        private readonly ConcurrentDictionary<AmbitoAcceso, (Autorizacion Autorizacion, long Desde)> _estados = new();
        private readonly ConcurrentDictionary<AmbitoAcceso, long> _usos = new();

        public Autorizaciones(IClienteGobierno gobierno) { _gobierno = gobierno; }

        /// <exception cref="AccesoDenegadoException">el plano de control dice que no</exception>
        public Autorizacion Exigir(AmbitoAcceso a)
        {
            if (Vigente(a) is { } v)
            {
                return v;
            }
            Consultar(new[] { a });
            return Vigente(a) ?? throw new AccesoDenegadoException(
                $"la aplicacion no tiene una concesion vigente para {a.Empresa}/{a.Servicio}/{a.Perfil}");
        }

        /// <summary>null = denegada, o vencida sin poder renovarla.</summary>
        public Autorizacion? Vigente(AmbitoAcceso a)
        {
            _usos[a] = Stopwatch.GetTimestamp();
            return _estados.TryGetValue(a, out var e) && Stopwatch.GetElapsedTime(e.Desde) < e.Autorizacion.Vigencia ? e.Autorizacion : null;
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

        private void Consultar(AmbitoAcceso[] l)
        {
            long antes = Stopwatch.GetTimestamp(); // la vigencia se cuenta desde que se pregunta, con el reloj de aqui
            IReadOnlyList<Autorizacion?> r = _gobierno.Autorizar(l);
            for (int i = 0; i < l.Length; i++)
            {
                if (r[i] is { } a)
                {
                    _estados[l[i]] = (a, antes);
                }
                else
                {
                    _estados.TryRemove(l[i], out _);
                }
            }
        }
    }
}
