#nullable disable
using System;
using System.Collections;
using System.Collections.Generic;
using System.Data;
using System.Data.Common;
using System.Linq;

namespace Jofrantoba.Go.ControlPlane.Tests
{
    /// <summary>
    /// Doble de <see cref="DbConnection"/> para pruebas sin BD: captura el SQL preparado, los
    /// parametros enlazados (por nombre) y las ejecuciones. Permite asertar que la propagacion usa
    /// consultas <b>parametrizadas</b>, no concatenadas. Equivale al ConexionCaptura (proxy JDBC) de Java.
    /// </summary>
    public sealed class ConexionCaptura : DbConnection
    {
        public readonly List<string> SqlsPreparados = new();
        public readonly List<string> Ejecutados = new();
        public readonly Dictionary<string, object> Parametros = new();
        public bool Cerrada;

        public DbConnection Conexion => this;

        protected override DbCommand CreateDbCommand() => new ComandoCaptura(this);

        public override string ConnectionString { get; set; } = "";
        public override string Database => "";
        public override string DataSource => "";
        public override string ServerVersion => "";
        public override ConnectionState State => Cerrada ? ConnectionState.Closed : ConnectionState.Open;
        public override void ChangeDatabase(string databaseName) { }
        public override void Close() { Cerrada = true; }
        public override void Open() { }
        protected override DbTransaction BeginDbTransaction(IsolationLevel il) => new TxCaptura(this);

        private sealed class TxCaptura : DbTransaction
        {
            private readonly ConexionCaptura _cap;
            public TxCaptura(ConexionCaptura cap) { _cap = cap; }
            public override IsolationLevel IsolationLevel => IsolationLevel.ReadCommitted;
            protected override DbConnection DbConnection => _cap;
            public override void Commit() => _cap.Ejecutados.Add("COMMIT");
            public override void Rollback() => _cap.Ejecutados.Add("ROLLBACK");
        }

        private sealed class ComandoCaptura : DbCommand
        {
            private readonly ConexionCaptura _cap;
            private readonly ColeccionParametros _parametros = new();
            public ComandoCaptura(ConexionCaptura cap) { _cap = cap; }

            public override string CommandText { get; set; } = "";
            public override int CommandTimeout { get; set; }
            public override CommandType CommandType { get; set; }
            public override bool DesignTimeVisible { get; set; }
            public override UpdateRowSource UpdatedRowSource { get; set; }
            protected override DbConnection DbConnection { get; set; }
            protected override DbParameterCollection DbParameterCollection => _parametros;
            protected override DbTransaction DbTransaction { get; set; }

            public override void Cancel() { }
            public override void Prepare() { }
            protected override DbParameter CreateDbParameter() => new ParametroCaptura();
            protected override DbDataReader ExecuteDbDataReader(CommandBehavior behavior)
                => throw new NotSupportedException();

            public override int ExecuteNonQuery()
            {
                _cap.SqlsPreparados.Add(CommandText);
                _cap.Ejecutados.Add(CommandText);
                foreach (DbParameter p in _parametros)
                {
                    _cap.Parametros[p.ParameterName] = p.Value is DBNull ? null : p.Value;
                }
                return 0;
            }

            public override object ExecuteScalar() => null;
        }

        private sealed class ParametroCaptura : DbParameter
        {
            public override DbType DbType { get; set; }
            public override ParameterDirection Direction { get; set; }
            public override bool IsNullable { get; set; }
            public override string ParameterName { get; set; } = "";
            public override string SourceColumn { get; set; } = "";
            public override object Value { get; set; }
            public override bool SourceColumnNullMapping { get; set; }
            public override int Size { get; set; }
            public override DataRowVersion SourceVersion { get; set; }
            public override void ResetDbType() { }
        }

        private sealed class ColeccionParametros : DbParameterCollection
        {
            private readonly List<DbParameter> _items = new();
            public override int Count => _items.Count;
            public override object SyncRoot => ((ICollection)_items).SyncRoot;
            public override int Add(object value) { _items.Add((DbParameter)value); return _items.Count - 1; }
            public override void AddRange(Array values) { foreach (var v in values) _items.Add((DbParameter)v); }
            public override void Clear() => _items.Clear();
            public override bool Contains(object value) => _items.Contains((DbParameter)value);
            public override bool Contains(string value) => _items.Any(p => p.ParameterName == value);
            public override void CopyTo(Array array, int index) => ((ICollection)_items).CopyTo(array, index);
            public override IEnumerator GetEnumerator() => _items.GetEnumerator();
            public override int IndexOf(object value) => _items.IndexOf((DbParameter)value);
            public override int IndexOf(string parameterName) => _items.FindIndex(p => p.ParameterName == parameterName);
            public override void Insert(int index, object value) => _items.Insert(index, (DbParameter)value);
            public override void Remove(object value) => _items.Remove((DbParameter)value);
            public override void RemoveAt(int index) => _items.RemoveAt(index);
            public override void RemoveAt(string parameterName) => _items.RemoveAt(IndexOf(parameterName));
            protected override DbParameter GetParameter(int index) => _items[index];
            protected override DbParameter GetParameter(string parameterName) => _items[IndexOf(parameterName)];
            protected override void SetParameter(int index, DbParameter value) => _items[index] = value;
            protected override void SetParameter(string parameterName, DbParameter value) => _items[IndexOf(parameterName)] = value;
        }
    }
}
