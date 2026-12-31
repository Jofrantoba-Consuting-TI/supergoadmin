-- Plano de control de GO Observador: unica fuente de verdad de la configuracion.
-- Precedencia: perfil "general" < perfil compartido < ajustes propios de la fuente.

-- La validacion vive aqui: una configuracion invalida no llega a existir, la escriba quien la escriba.
CREATE FUNCTION ajustes_validos(a jsonb) RETURNS boolean LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE k text; v jsonb; x numeric;
BEGIN
  IF jsonb_typeof(a) <> 'object' THEN RETURN false; END IF;
  FOR k, v IN SELECT * FROM jsonb_each(a) LOOP
    IF k IN ('lote','lote_ms','ventana','pausa_us') THEN
      IF jsonb_typeof(v) <> 'number' THEN RETURN false; END IF;
      x := v::text::numeric;
      IF x <> trunc(x) OR NOT (CASE k WHEN 'lote' THEN x BETWEEN 1 AND 200000 WHEN 'lote_ms' THEN x BETWEEN 1 AND 1000
        WHEN 'ventana' THEN x BETWEEN 8192 AND 4194304 ELSE x BETWEEN 0 AND 20000 END) THEN RETURN false; END IF;
    ELSIF k IN ('reenviar','recargar') THEN  -- recargar: volver a leer una tabla cuyo esquema cambio
      IF jsonb_typeof(v) <> 'boolean' THEN RETURN false; END IF;
    ELSIF k = 'compresion' THEN
      IF v NOT IN ('"none"','"lz4"','"zstd"','"snappy"') THEN RETURN false; END IF;
    ELSIF k = 'incluir' THEN  -- datos que viajan dentro de cada cambio, ademas de los minimos
      IF jsonb_typeof(v) <> 'array' OR NOT v <@ '["ts","tc","motor","vm","vl","bd","snap","or","pk"]' THEN RETURN false; END IF;
    ELSE RETURN false;
    END IF;
  END LOOP;
  RETURN true;
END $$;

CREATE TABLE revision (unica boolean PRIMARY KEY DEFAULT true CHECK (unica), n bigint NOT NULL);
CREATE TABLE perfil (nombre text PRIMARY KEY, ajustes jsonb NOT NULL DEFAULT '{}' CONSTRAINT ajustes_validos CHECK (ajustes_validos(ajustes)));
-- Conjunto de planos de datos que se reparten las mismas fuentes; tambien es el prefijo de sus topicos.
CREATE TABLE grupo (nombre text PRIMARY KEY);
CREATE TABLE fuente (
  grupo text NOT NULL REFERENCES grupo ON DELETE CASCADE, fuente text NOT NULL, empresa text NOT NULL,
  particion int NOT NULL CHECK (particion >= 0), activa boolean NOT NULL DEFAULT true, perfil text NOT NULL DEFAULT 'general' REFERENCES perfil,
  host text NOT NULL, puerto int NOT NULL DEFAULT 5432, base text NOT NULL,
  -- Referencia a OpenBao, nunca un usuario ni una clave: cualquier otra cosa se rechaza.
  credencial text NOT NULL CONSTRAINT solo_referencia CHECK (credencial ~ '^(openbao|vault):[a-z0-9_-]+/creds/[A-Za-z0-9_.-]+$'),
  slot text NOT NULL, publicacion text NOT NULL, encarnacion text NOT NULL DEFAULT '1',
  -- Otra credencial, solo para leer filas en una carga. Sin ella la fuente no admite cargas.
  credencial_lectura text CONSTRAINT solo_referencia_lectura CHECK (credencial_lectura ~ '^(openbao|vault):[a-z0-9_-]+/creds/[A-Za-z0-9_.-]+$'),
  ajustes jsonb NOT NULL DEFAULT '{}' CONSTRAINT ajustes_validos CHECK (ajustes_validos(ajustes)),
  PRIMARY KEY (grupo, fuente), UNIQUE (grupo, particion), UNIQUE (host, puerto, base, slot));
CREATE TABLE historial (n bigint NOT NULL, hora timestamptz NOT NULL DEFAULT clock_timestamp(), quien text NOT NULL DEFAULT session_user, tabla text NOT NULL, antes jsonb, despues jsonb);

-- Lo que informan los planos de datos.
CREATE TABLE estado (grupo text, fuente text, plano_datos text NOT NULL, rev bigint NOT NULL, estado text NOT NULL, detalle text, hora timestamptz NOT NULL, PRIMARY KEY (grupo, fuente));
CREATE TABLE evento (id text PRIMARY KEY, grupo text NOT NULL, fuente text NOT NULL, plano_datos text NOT NULL, tipo text NOT NULL, rev bigint NOT NULL, detalle text, hora timestamptz NOT NULL);

-- Cargas: copiar una tabla sin detener su captura. Se piden con un insert; tabla '*' = todas las publicadas.
CREATE TABLE carga (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, grupo text NOT NULL, fuente text NOT NULL, tabla text NOT NULL,
  motivo text NOT NULL DEFAULT 'pedida', version text, lote int NOT NULL DEFAULT 5000 CHECK (lote BETWEEN 1 AND 100000),
  tramos int NOT NULL DEFAULT 4 CHECK (tramos BETWEEN 1 AND 256), pausa_ms int NOT NULL DEFAULT 0 CHECK (pausa_ms BETWEEN 0 AND 60000),
  estado text NOT NULL DEFAULT 'PEDIDA', snapshot text, detalle text, vence timestamptz, pedida timestamptz NOT NULL DEFAULT clock_timestamp(), fin timestamptz,
  FOREIGN KEY (grupo, fuente) REFERENCES fuente ON DELETE CASCADE, UNIQUE (grupo, fuente, tabla, version));
-- Cada tramo lo toma un cargador por tiempo limitado; si muere, otro sigue desde "ultimo".
CREATE TABLE tramo (carga bigint REFERENCES carga ON DELETE CASCADE, n int, desde text, hasta text, ultimo jsonb, filas bigint NOT NULL DEFAULT 0,
  estado text NOT NULL DEFAULT 'PENDIENTE', duenio text, vence timestamptz, fallos int NOT NULL DEFAULT 0, PRIMARY KEY (carga, n));

-- La fila unica se bloquea hasta el commit: las revisiones se confirman en orden y ninguna queda atras.
CREATE FUNCTION anotar() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r bigint;
BEGIN
  UPDATE revision SET n = n + 1 RETURNING n INTO r;
  INSERT INTO historial (n, tabla, antes, despues) VALUES (r, TG_TABLE_NAME, CASE WHEN TG_OP <> 'INSERT' THEN to_jsonb(OLD) END, CASE WHEN TG_OP <> 'DELETE' THEN to_jsonb(NEW) END);
  PERFORM pg_notify('plano', '');
  RETURN NULL;
END $$;
CREATE TRIGGER anotar AFTER INSERT OR UPDATE OR DELETE ON perfil FOR EACH ROW EXECUTE FUNCTION anotar();
CREATE TRIGGER anotar AFTER INSERT OR UPDATE OR DELETE ON grupo  FOR EACH ROW EXECUTE FUNCTION anotar();
CREATE TRIGGER anotar AFTER INSERT OR UPDATE OR DELETE ON fuente FOR EACH ROW EXECUTE FUNCTION anotar();

-- Documento que se lleva a cache y que un plano de datos lee directo de aqui si la cache no responde.
CREATE VIEW configuracion AS
SELECT g.nombre AS grupo, r.n AS rev, jsonb_build_object('rev', r.n, 'fuentes', coalesce(jsonb_agg(
         (to_jsonb(f) - 'ajustes' - 'perfil' - 'grupo') || jsonb_build_object('ajustes', gen.ajustes || p.ajustes || f.ajustes) ORDER BY f.particion)
         FILTER (WHERE f.fuente IS NOT NULL), '[]')) AS doc
FROM revision r CROSS JOIN grupo g JOIN perfil gen ON gen.nombre = 'general'
LEFT JOIN fuente f ON f.grupo = g.nombre LEFT JOIN perfil p ON p.nombre = f.perfil
GROUP BY g.nombre, r.n;

-- Fuentes que nadie esta atendiendo.
CREATE VIEW desatendida AS
SELECT f.grupo, f.fuente, e.estado, e.hora FROM fuente f LEFT JOIN estado e USING (grupo, fuente)
WHERE f.activa AND (e.hora IS NULL OR e.estado <> 'LEYENDO' OR e.hora < now() - interval '15 s');

INSERT INTO revision (n) VALUES (1);
INSERT INTO perfil VALUES
  ('general', '{"incluir":[],"lote":50000,"lote_ms":100,"ventana":32768,"pausa_us":3000,"compresion":"lz4","reenviar":false,"recargar":false}'),
  ('completo', '{"incluir":["ts","tc","motor","vm","vl","bd","snap","or","pk"]}');
-- OpenBao crea usuarios temporales en estos grupos.
CREATE ROLE vaultadmin LOGIN CREATEROLE;
CREATE ROLE rol_control NOLOGIN;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO rol_control;
GRANT INSERT, UPDATE ON estado, evento TO rol_control;
CREATE ROLE rol_datos NOLOGIN;    -- respaldo de los planos de datos: solo leer el documento
GRANT SELECT ON configuracion TO rol_datos;
CREATE ROLE rol_carga NOLOGIN;
GRANT SELECT ON configuracion TO rol_carga;
GRANT SELECT, INSERT, UPDATE ON carga, tramo TO rol_carga;
GRANT rol_control, rol_datos, rol_carga TO vaultadmin WITH ADMIN OPTION, INHERIT FALSE;
