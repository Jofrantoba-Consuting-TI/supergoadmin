using System;
using System.Data.Common;

namespace Jofrantoba.Go.Sdk
{
    /// <summary>
    /// Política de reintento para transacciones bajo alta concurrencia (ADR-018, alta
    /// transaccionalidad). Reintenta solo errores <b>transitorios</b> (deadlock, fallo de
    /// serialización, timeout, caída de conexión, recursos insuficientes) con <b>backoff
    /// exponencial + jitter</b>; todo lo demás falla de inmediato (fail-closed). La clasificación
    /// es portable: usa <see cref="DbException.SqlState"/> (SQLSTATE), no un driver concreto.
    /// </summary>
    public sealed class PoliticaReintento
    {
        /// <summary>Número máximo de intentos (incluye el primero). 1 = sin reintento.</summary>
        public int MaxIntentos { get; init; } = 4;

        public TimeSpan RetardoBase { get; init; } = TimeSpan.FromMilliseconds(20);
        public TimeSpan RetardoTope { get; init; } = TimeSpan.FromSeconds(2);
        public double Factor { get; init; } = 2.0;

        /// <summary>Clasificador de transitoriedad (por defecto, por SQLSTATE).</summary>
        public Func<Exception, bool> EsTransitorio { get; init; } = EsTransitorioPorDefecto;

        public static readonly PoliticaReintento PorDefecto = new();
        public static readonly PoliticaReintento SinReintento = new() { MaxIntentos = 1 };

        private static readonly Random Rng = new();

        /// <summary>Retardo antes del próximo intento (backoff exponencial acotado, con jitter 50–100%).</summary>
        public TimeSpan Retardo(int intentosRealizados)
        {
            double ms = RetardoBase.TotalMilliseconds * Math.Pow(Factor, Math.Max(0, intentosRealizados - 1));
            ms = Math.Min(ms, RetardoTope.TotalMilliseconds);
            double j;
            lock (Rng) { j = Rng.NextDouble(); }
            return TimeSpan.FromMilliseconds(ms * (0.5 + 0.5 * j));
        }

        /// <summary>
        /// La BD <b>respondio</b> que no confirmo? Solo entonces es seguro repetir tras fallar un commit: restriccion
        /// diferida (clase 23 y 44) o transaccion deshecha (clase 40, salvo 40003, que es "no se sabe"; ORA-02091). Un
        /// corte o un tiempo agotado no dicen nada.
        /// </summary>
        internal static bool CommitRechazado(Exception e)
        {
            string s = (e as DbException)?.SqlState ?? "";
            return s.StartsWith("23", StringComparison.Ordinal) || s.StartsWith("44", StringComparison.Ordinal)
                || (s.StartsWith("40", StringComparison.Ordinal) && s != "40003")
                || (e is DbException && e.Message.StartsWith("ORA-02091", StringComparison.Ordinal));
        }

        /// <summary>
        /// Transitorio por SQLSTATE (recorre la cadena de causas): deadlock 40P01, serialización
        /// 40001, timeout 57014, clase 08 (conexión), clase 53 (recursos), 57P (intervención), y
        /// <see cref="TimeoutException"/>. Todo lo demás es permanente (no se reintenta).
        /// </summary>
        public static bool EsTransitorioPorDefecto(Exception e)
        {
            for (Exception? cur = e; cur != null; cur = cur.InnerException)
            {
                if (cur is TimeoutException)
                {
                    return true;
                }
                if (cur is DbException db && db.SqlState is string s && s.Length > 0)
                {
                    if (s is "40P01" or "40001" or "57014")
                    {
                        return true; // deadlock · serialización · timeout de sentencia
                    }
                    if (s.StartsWith("08", StringComparison.Ordinal) ||   // excepción de conexión
                        s.StartsWith("53", StringComparison.Ordinal) ||   // recursos insuficientes (memoria/disco/conexiones)
                        s.StartsWith("57P", StringComparison.Ordinal))    // intervención del operador
                    {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /// <summary>Se agotaron los reintentos de una transacción transitoria (fail-closed).</summary>
    public sealed class ReintentosAgotadosException : Exception
    {
        public int Intentos { get; }

        public ReintentosAgotadosException(string mensaje, int intentos, Exception causa)
            : base(mensaje, causa)
        {
            Intentos = intentos;
        }
    }
}
