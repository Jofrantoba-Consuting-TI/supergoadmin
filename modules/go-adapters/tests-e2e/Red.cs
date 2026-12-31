using System;
using System.Collections.Concurrent;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Threading.Tasks;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>
    /// Red entre la replica y un servidor que se puede estropear: asi se provocan los casos en que nadie sabe que
    /// paso. Paridad con Red de Java.
    /// </summary>
    internal sealed class Red : IDisposable
    {
        private readonly TcpListener _entrada = new(IPAddress.Loopback, 0);
        private readonly ConcurrentBag<TcpClient> _haciaServidor = new();
        private readonly int _destino;

        /// <summary>Nada llega al otro lado, en ningun sentido; las conexiones siguen abiertas.</summary>
        public volatile bool Muda;
        /// <summary>Las conexiones nuevas esperan.</summary>
        public volatile bool Detenida;
        /// <summary>Ante esta respuesta del servidor, corta a la aplicacion pero deja abierto el lado del servidor.</summary>
        public volatile Func<byte[], bool> CortarAnte = _ => false;
        public volatile bool Corto;

        public Red(int destino)
        {
            _destino = destino;
            _entrada.Start();
            _ = Task.Run(async () =>
            {
                try
                {
                    while (true) { _ = Atender(await _entrada.AcceptTcpClientAsync()); }
                }
                catch (Exception e) when (e is SocketException or ObjectDisposedException or InvalidOperationException) { /* se cerro */ }
            });
        }

        public int Puerto => ((IPEndPoint)_entrada.LocalEndpoint).Port;

        private async Task Atender(TcpClient app)
        {
            while (Detenida) { await Task.Delay(20); }
            var s = new TcpClient();
            await s.ConnectAsync(IPAddress.Loopback, _destino);
            _haciaServidor.Add(s);
            _ = Copiar(app, s, true);
            await Copiar(s, app, false);
        }

        private async Task Copiar(TcpClient de, TcpClient a, bool ida)
        {
            var b = new byte[16384];
            try
            {
                int n;
                while ((n = await de.GetStream().ReadAsync(b)) > 0)
                {
                    if (!ida && CortarAnte(b.AsSpan(0, n).ToArray()))
                    {
                        Corto = true;
                        a.Dispose();
                        return;
                    }
                    if (!Muda) { await a.GetStream().WriteAsync(b.AsMemory(0, n)); }
                }
            }
            catch (Exception e) when (e is IOException or ObjectDisposedException or InvalidOperationException) { /* cortada */ }
            if (!Muda && !Corto) { a.Dispose(); }
        }

        /// <summary>El servidor por fin se entera de que no hay nadie.</summary>
        public void CortarServidor()
        {
            foreach (TcpClient s in _haciaServidor) { s.Dispose(); }
        }

        public void Dispose()
        {
            _entrada.Stop();
            CortarServidor();
        }
    }
}
