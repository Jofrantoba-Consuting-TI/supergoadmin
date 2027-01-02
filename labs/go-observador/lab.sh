#!/usr/bin/env bash
# Uso: bash lab.sh <fallas|medidas|bajar|subir|base|credenciales|mata_observador|mata_flink|mata_kafka|zombi|retencion|control|recupera|copia|impacto|esquema|autocommit|latencia_auto|latencia|replica|capacidad oltp|capacidad masivo>
set -uo pipefail
cd "$(dirname "$0")"
export MSYS_NO_PATHCONV=1
PKG=com.jofrantoba.go.lab.observador
DC="docker compose"
BOVEDA=go-observador-lab-openbao-1; . ./boveda.sh
mkdir -p evidencia

jv()    { docker exec "${ENVS[@]}" go-observador-lab-banco-1 java -Xmx${JVM_MB:-640}m -cp '/lab/lab.jar:/opt/flink/lib/*' "$PKG.$1" "${@:2}" 2>&1 | grep -vE 'SLF4J|log4j|StatusLogger|WARNING'; }
ENVS=(-e KAFKA=kafka:9092)
plano() { docker exec go-observador-lab-pg-control-1 psql -h 127.0.0.1 -U postgres -d plano -Atqc "$1"; }
sql()   { docker exec "go-observador-lab-$1-1" psql -h 127.0.0.1 -U postgres -d banco -Atqc "$2"; }
c()     { echo "go-observador-lab-$1-1"; }
topico(){ docker exec "$(c kafka)" /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --create --if-not-exists --topic "$1" --partitions "$2" "${@:3}" >/dev/null; }
carga() { jv Banco carga "$1" "${2:-8}" "${3:-25}"; }
verificar() { echo "--- verificacion acumulada: $1"; JVM_MB=1500 jv Verificador; }
alta() { # $1 grupo, $2 perfil, $3 slot, $4 publicacion, $5 fuente=host,... -> deja el grupo con exactamente esas fuentes
  local i=0 q="insert into grupo values ('$1') on conflict do nothing;" n="''"
  for x in ${5//,/ }; do q+="insert into fuente(grupo,fuente,empresa,particion,perfil,host,base,credencial,slot,publicacion) values ('$1','${x%%=*}','demo',$i,'$2','${x##*=}','banco','openbao:database/creds/cdc-$(sed 's/-replica//' <<<"${x##*=}")','$3','$4') on conflict (grupo,fuente) do update set host=excluded.host;"; n+=",'${x%%=*}'"; i=$((i+1)); done
  plano "begin; $q delete from fuente where grupo='$1' and fuente not in ($n); commit"; }
esperar_slot() { # $1 bd, $2 slot
  for _ in $(seq 60); do [ "$(sql "$1" "select count(*) from pg_replication_slots where slot_name='$2' and active")" = 1 ] && return 0; sleep 1; done
  echo "FAIL  slot $2 de $1 sin lector"; return 1; }
duenio() { # contenedor que lee la fuente $1 ahora mismo
  local ip; ip=$(sql "$1" "select host(client_addr) from pg_stat_replication r join pg_replication_slots s on s.active_pid=r.pid where s.slot_name='go_obs'")
  for o in obs-1 obs-2 obs-3; do [ "$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$(c $o)")" = "$ip" ] && [ -n "$ip" ] && echo "$o"; done; }

enviar_job() {
  for _ in $(seq 20); do docker exec "$(c jobmanager)" curl -sf localhost:8081/overview 2>/dev/null | grep -q '"slots-total":2' && break; sleep 1; done
  docker exec "$(c jobmanager)" flink run -d -c $PKG.JobConciliacion /lab/lab.jar > evidencia/envio.log 2>&1
  grep -q JobID evidencia/envio.log || { echo "FAIL  no se envio el trabajo de Flink"; tail -20 evidencia/envio.log; return 1; }
  grep JobID evidencia/envio.log; }

subir() {
  boveda_testigos   # cdc() hace bajar; subir en el mismo proceso: sin esto los testigos se montan como directorios
  $DC up -d --wait pg-a pg-b kafka pg-control && $DC up -d cache openbao || exit 1
  boveda_lista; for b in pg-a:banco pg-b:banco pg-control:plano; do boveda_bd "$(c ${b%:*})" ${b%:*} ${b#*:}; done
  boveda_rol cdc-pg-a pg-a rol_observador 60s REPLICATION   # vigencia corta a proposito: se releva durante todas las pruebas
  boveda_rol cdc-pg-b pg-b rol_observador 1h REPLICATION
  boveda_rol plano-control pg-control rol_control 1h; boveda_rol plano-datos pg-control rol_datos 1h
  boveda_rol carga-pg-a pg-a rol_carga 1h; boveda_rol carga-pg-b pg-b rol_carga 1h; boveda_rol plano-carga pg-control rol_carga 1h
  $DC up -d control-1 control-2 jobmanager taskmanager banco || exit 1
  topico cdc.fuentes 4; topico cdc.posiciones 4 --config cleanup.policy=compact
  topico cdc.esquemas 1 --config cleanup.policy=compact; topico cap.esquemas 1 --config cleanup.policy=compact
  topico cdc.crudo 6; topico go.operaciones 6; topico auditoria.conciliada 6; topico canonico.pagos 6; topico cdc.alertas 1
  topico cdc.filas 6; topico cdc.avisos 1; topico cap.avisos 1; topico copia.filas 6 --config cleanup.policy=compact
  topico cap.fuentes 4; topico cap.posiciones 4 --config cleanup.policy=compact; topico cap.crudo 6
  plano "insert into perfil values ('banca','{\"reenviar\":true,\"recargar\":true}'); insert into grupo values ('cdc')"
  alta cdc banca go_obs go_pub banco-a=pg-a
  $DC up -d obs-1 obs-2 obs-3
  esperar_slot pg-a go_obs && alta cdc banca go_obs go_pub banco-a=pg-a,banco-b=pg-b && esperar_slot pg-b go_obs   # la segunda se agrega en caliente
  plano "update fuente set credencial_lectura='openbao:database/creds/carga-'||host where grupo='cdc'"
  enviar_job || exit 1; $DC up -d cargador-1 cargador-2
  echo "banco-a lo lee $(duenio pg-a); banco-b lo lee $(duenio pg-b)"; }

base() {
  for b in pg-a pg-b; do sql $b "insert into legado.tmov01(tipo,ncre,ncuo,imp,mon,ref) select '07',g,1,350,'PEN','LEGADO' from generate_series(1,5) g"; done
  carga 15; verificar "sin fallas"; }

credenciales() { # la clave nunca se configura; rotar en GO alcanza tambien al CDC, sin perder ni repetir
  rechaza "una clave escrita en la configuracion" solo_referencia "update fuente set credencial='postgres:clave123' where fuente='banco-a'"
  ok "el CDC no entra sin clave" "$(docker exec "$(c banco)" bash -c 'exec 3<>/dev/tcp/pg-a/5432' 2>/dev/null; docker exec "$(c pg-b)" psql -w -h pg-a -U vaultadmin -d banco -Atqc 'select 1' 2>&1 | grep -c 'no password supplied')" 1
  carga 60 & local w=$!; sleep 3
  local u; u=$(usuario pg-a); echo "banco-a entra como $u"
  jv Rotar demo banco-a pg-a 15; jv Rotar demo banco-b pg-b 15
  [ "$(usuario pg-a)" != "$u" ] && slot_es pg-a t "banco-a sigue leyendo con otro usuario" || echo "FAIL  no cambio de usuario"
  jv Rotar demo banco-b pg-b 0; slot_es pg-b t "banco-b se recupera de la rotacion de emergencia"
  echo "-- OpenBao no responde"; docker pause "$BOVEDA" >/dev/null; u=$(usuario pg-a)
  plano "update fuente set ajustes='{\"lote\":30000}' where fuente='banco-b'"; sleep 8
  ok "sin OpenBao, ambas siguen leyendo" "$(sql pg-a "select active from pg_replication_slots where slot_name='go_obs'")$(sql pg-b "select active from pg_replication_slots where slot_name='go_obs'")" tt
  docker unpause "$BOVEDA" >/dev/null; hasta "el cambio en espera se aplica al volver OpenBao" "select count(*) from estado where grupo='cdc' and estado='LEYENDO' and rev=(select n from revision)" 2 25
  plano "update fuente set ajustes='{}' where fuente='banco-b'"; wait $w
  echo "DATO  relevos de credencial de banco-a: $(for o in 1 2 3; do docker logs "$(c obs-$o)" 2>&1; done | grep -c 'CREDENCIAL banco-a relevada')"
  ok "ninguna clave en la BD central ni en la cache" "$( { plano 'table fuente'; plano 'table historial'; docker exec "$(c cache)" sh -c 'cli=$(command -v valkey-cli || command -v redis-cli); for k in $($cli --scan); do case $($cli type $k) in string) $cli get $k;; hash) $cli hgetall $k;; esac; done'; } | grep -ciE 'password|secreto|clave')" 0
  verificar "credenciales"; }
usuario() { sql "$1" "select a.usename from pg_replication_slots s join pg_stat_activity a on a.pid=s.active_pid where s.slot_name='go_obs'"; }

mata_observador() { # el dueño muere a mitad de carga, tres veces
  carga 45 & local w=$!
  for _ in 1 2 3; do sleep 3; local o=""; for _ in $(seq 100); do o=$(duenio pg-a); [ -n "$o" ] && break; sleep 0.2; done
    [ -n "$o" ] && echo "mato $o" || echo "FAIL  banco-a sin lector"; docker kill "$(c "$o")" >/dev/null && docker start "$(c "$o")" >/dev/null; done
  kill -0 $w 2>/dev/null && echo "PASS  hubo carga durante las tres muertes" || echo "FAIL  la carga termino antes"
  wait $w; verificar "observador muerto"; }

mata_flink() { carga 16 & local w=$!; sleep 6; echo "mato taskmanager"; docker kill "$(c taskmanager)" >/dev/null; sleep 2; docker start "$(c taskmanager)" >/dev/null; wait $w; verificar "Flink muerto"; }

mata_kafka() { carga 16 & local w=$!; sleep 5; echo "mato kafka"; docker kill "$(c kafka)" >/dev/null; sleep 4; docker start "$(c kafka)" >/dev/null; wait $w; verificar "Kafka muerto"; }

zombi() { # el dueño se congela, otro toma la fuente y el primero revive con datos viejos en memoria
  carga 30 & local w=$!; sleep 5; local o; o=$(duenio pg-a); echo "congelo $o"; docker pause "$(c "$o")" >/dev/null
  sleep 18; echo "ahora lee $(duenio pg-a); revive $o"; docker unpause "$(c "$o")" >/dev/null; wait $w
  sleep 3; docker logs --since 20s "$(c "$o")" 2>&1 | grep -E 'VALLADO|SUELTO|REINTENTO|ASIGNADA|LEYENDO' | cut -c1-200
  echo "lectores activos de banco-a: $(sql pg-a "select count(*) from pg_replication_slots where active and slot_name='go_obs'")"
  verificar "zombi"; }

retencion() { # el observador se detiene y el log supera el limite: la BD sigue y el hueco se declara
  sql pg-b "alter system set max_slot_wal_keep_size='64MB'" ; sql pg-b "select pg_reload_conf()" >/dev/null
  $DC stop obs-1 obs-2 obs-3 2>/dev/null
  local antes; antes=$(sql pg-b "select count(*) from tmov01")
  ENVS=(-e KAFKA=kafka:9092 -e FUENTES=banco-b=pg-b); carga 4
  local perdibles=$(( $(sql pg-b "select count(*) from tmov01") - antes ))
  for _ in 1 2 3; do sql pg-b "insert into tvol09(a,relleno) select g, repeat('x',300) from generate_series(1,250000) g"; sql pg-b "checkpoint"; done
  echo "slot: $(sql pg-b "select wal_status||' '||coalesce(invalidation_reason,'') from pg_replication_slots where slot_name='go_obs'")"
  echo "la BD sigue escribiendo: $(sql pg-b "with i as (insert into tvol09(a) values (0) returning 1) select count(*) from i") fila"
  $DC start obs-1 obs-2 obs-3 2>/dev/null; esperar_slot pg-b go_obs; esperar_slot pg-a go_obs; sleep 2; carga 5
  ENVS=(-e KAFKA=kafka:9092 -e ESPERA=25)
  verificar "hueco: se ESPERAN $perdibles operaciones ausentes y declaradas" | tee evidencia/hueco.log
  grep -q "perdidas -> $perdibles\$" evidencia/hueco.log && grep -q 'HUECO_DECLARADO=1' evidencia/hueco.log && echo "PASS  ausentes = exactamente las del hueco, y hay una alerta" || echo "FAIL  hueco mal contabilizado"
  sql pg-b "alter system set max_slot_wal_keep_size='4GB'"; sql pg-b "select pg_reload_conf()" >/dev/null; }

respaldo() { docker exec -u postgres "$(c pg-b)" bash -c "rm -rf /archivo/$1; pg_basebackup -h 127.0.0.1 -U postgres -D /archivo/$1 -c fast -X stream" && sql pg-b "select pg_log_standby_snapshot()" >/dev/null; }   # la marca permite leer el log desde este respaldo
rescate() { # $1 respaldo: arranca la instancia de rescate, detenida justo donde termina ese respaldo
  $DC --profile rescate rm -sf pg-rescate >/dev/null 2>&1; BASE=$1 $DC --profile rescate create pg-rescate >/dev/null 2>&1
  printf 'local all all trust\nhost all all all trust\nhost replication all all trust\n' > evidencia/hba; docker cp -q evidencia/hba "$(c pg-rescate)":/tmp/hba; 
  printf 'case $1 in *.history) exec cp /archivo/$1 $2;; esac\n[ -e /tmp/abrir ] || exit 1  # aun no: PostgreSQL usa lo que trae el respaldo y vuelve a pedir\nexec cp /archivo/$1 $2\n' > evidencia/traer; docker cp -q evidencia/traer "$(c pg-rescate)":/tmp/traer; $DC --profile rescate start pg-rescate >/dev/null 2>&1
  for _ in $(seq 60); do [ "$(sql pg-rescate 'select pg_is_in_recovery()' 2>/dev/null)" = t ] && return 0; sleep 0.5; done; echo "FAIL  el rescate no arranco"; docker logs "$(c pg-rescate)" 2>&1 | tail -5; return 1; }
recuperar() { # $1 "mata" para matarlo a la mitad
  docker exec -d "${ENVS[@]}" -e PREFIJO=cdc -e CACHE=cache:6379 -e PLANO_BD=pg-control:5432/plano "$(c banco)" bash -c "java -Xmx400m -cp '/lab/lab.jar:/opt/flink/lib/*' $PKG.Recuperador banco-b jdbc:postgresql://pg-rescate:5432/banco > /tmp/rec.log 2>&1"
  for _ in $(seq 100); do [ "$(sql pg-rescate "select count(*) from pg_stat_activity where query like 'CREATE_REPLICATION_SLOT%'")" = 1 ] && break; docker exec "$(c banco)" grep -qE 'HUECO REC|Exception' /tmp/rec.log && break; sleep 0.2; done
  [ "${1:-}" = mata ] && docker exec -d "$(c banco)" bash -c 'until grep -q AVANCE /tmp/rec.log; do sleep 0.005; done; pkill -9 -f Recuperador; echo "MUERTO tras un AVANCE" >> /tmp/rec.log'
  docker exec "$(c pg-rescate)" touch /tmp/abrir
  for _ in $(seq 400); do
    docker exec "$(c banco)" pgrep -f Recuperador >/dev/null || break; sleep 0.2; done
  docker exec "$(c banco)" grep -E 'HUECO|SLOT|AVANCE|MUERTO|RECUPERADO|Exception' /tmp/rec.log | cut -c1-220; }

recupera() { provoca_hueco; rellena; }
provoca_hueco() { # con carga, y con limpieza del catalogo dentro del hueco
  respaldo base; carga 4; sql pg-b "alter system set max_slot_wal_keep_size='64MB'"; sql pg-b "select pg_reload_conf()" >/dev/null
  $DC stop obs-1 obs-2 obs-3 2>/dev/null; local antes; antes=$(sql pg-b "select count(*) from tmov01"); local t0=$SECONDS
  local E=("${ENVS[@]}"); ENVS=(-e KAFKA=kafka:9092 -e FUENTES=banco-b=pg-b); carga 8 8 60; jv Banco autocommit 4 8 25; ENVS=("${E[@]}")
  # Limpieza del catalogo dentro del hueco: el caso dificil para leer el log desde una instancia de rescate.
  sql pg-b "do \$\$ begin for i in 1..200 loop execute 'create temp table z'||i||'(a int)'; execute 'drop table z'||i; end loop; end \$\$"; sql pg-b "vacuum full pg_attribute"; sql pg-b "vacuum pg_class"
  local n=$(( $(sql pg-b "select count(*) from tmov01") - antes ))
  for _ in 1 2 3; do sql pg-b "insert into tvol09(a,relleno) select g, repeat('x',300) from generate_series(1,250000) g"; sql pg-b "checkpoint"; done
  echo "slot: $(sql pg-b "select wal_status from pg_replication_slots where slot_name='go_obs'"), $n movimientos en el hueco"
  $DC start obs-1 obs-2 obs-3 2>/dev/null; esperar_slot pg-b go_obs; esperar_slot pg-a go_obs; respaldo tarde
  sleep $(( t0 + 135 > SECONDS ? t0 + 135 - SECONDS : 0 ))   # que en Flink ya hayan vencido los eventos de GO del hueco
  sql pg-b "select pg_switch_wal()" >/dev/null; }
rellena() { # lee el log archivado, con la captura en curso
  carga ${1:-85} & local w=$!
  echo "-- con un respaldo posterior al hueco"; rescate tarde && recuperar; docker exec "$(c banco)" grep -q 'NO RECUPERADO' /tmp/rec.log && echo "PASS  lo rechaza" || echo "FAIL  no lo rechazo"
  echo "-- con el respaldo anterior"; rescate base && recuperar mata; rescate base && recuperar   # la segunda, desde otra instancia
  kill -0 $w 2>/dev/null && echo "PASS  la captura siguio con carga durante la recuperacion" || echo "FAIL  la carga termino antes"
  $DC --profile rescate rm -sf pg-rescate >/dev/null 2>&1; wait $w; verificar "hueco recuperado"
  sql pg-b "alter system set max_slot_wal_keep_size='4GB'"; sql pg-b "select pg_reload_conf()" >/dev/null; }

cargadas() { hasta "$1" "select count(*) from carga where estado not in ('LISTA','RECHAZADA')" 0 "${2:-90}"; }
comparar_copia() { echo "--- copia contra la BD: $1"; JVM_MB=1500 jv Comparador; }
copia() { # carga inicial con escrituras, borrados, cambios de clave y vaciados; mueren cargador, lector y Flink
  docker exec "$(c banco)" rm -f /tmp/esperado
  ok "la credencial de carga no puede escribir" "$(sql pg-a "select count(*) from information_schema.role_table_grants where grantee='rol_carga' and privilege_type<>'SELECT'")" 0
  jv Ejercitador 45 & local e=$!; carga 40 & local w=$!; sleep 4
  plano "insert into carga(grupo,fuente,tabla,lote,tramos,pausa_ms) values ('cdc','banco-a','*',1000,4,200),('cdc','banco-b','*',1000,4,200)"
  hasta "la carga avanza" "select sum(filas)>8000 from tramo" t 30; local antes; antes=$(plano "select sum(filas) from tramo")
  echo "mato un cargador"; docker kill "$(c cargador-1)" >/dev/null; sleep 2; docker start "$(c cargador-1)" >/dev/null
  local o; o=$(duenio pg-a); echo "mato al lector $o"; docker kill "$(c "$o")" >/dev/null; docker start "$(c "$o")" >/dev/null; sleep 3
  echo "mato Flink"; docker kill "$(c taskmanager)" >/dev/null; sleep 2; docker start "$(c taskmanager)" >/dev/null
  ok "todo ocurrio con la carga a medias" "$(plano "select count(*)>0 from carga where estado='CARGANDO'")" t
  wait $e $w; cargadas "cargas terminadas"
  echo "DATO  tenia $antes filas al matarlo; retomados: $(for i in 1 2; do docker logs "$(c cargador-$i)" 2>&1; done | grep -c RETOMA) tramos"
  plano "select 'DATO  '||fuente||' '||tabla||' '||estado||' '||coalesce((select sum(filas) from tramo where carga=id),0)||' filas' from carga order by id"
  comparar_copia "carga inicial con fallas"; verificar "carga inicial"; }
impacto() { # la carga inicial, sin fallas ni pausas, mientras la app trabaja
  carga 60 & local w=$!; sleep 30
  plano "insert into carga(grupo,fuente,tabla) values ('cdc','banco-a','*'),('cdc','banco-b','*')"; cargadas "cargas terminadas"; wait $w
  plano "select 'DATO  '||sum(filas)||' filas en '||round(extract(epoch from (select max(fin)-min(pedida) from carga)),1)||' s' from tramo"
  jv Comparador $(plano "select (extract(epoch from min(pedida))*1000)::bigint||' '||(extract(epoch from max(fin))*1000)::bigint from carga"); }
esquema() { # cambios de esquema con carga, y otros con los lectores detenidos
  docker exec "$(c banco)" rm -f /tmp/esperado; local b q
  for b in pg-a pg-b; do sql $b "insert into tddl04(v,n,sobra) select 'v'||g, g, 's' from generate_series(1,3000) g"; done
  jv Ejercitador 60 novacia & local e=$!; carga 50 & local w=$!; sleep 3
  altera() { for b in pg-a pg-b; do sql $b "set lock_timeout='5s'; $1" >/dev/null; done; echo "     $1"; sleep "${2:-2}"; }
  altera "alter table tddl04 add extra text default 'x'"; altera "alter table tddl04 alter n type numeric(12,2) using n*2"
  altera "alter table tddl04 drop sobra"; altera "alter table tddl04 rename v to w"; altera "alter table ttip03 add nueva int default 5"
  altera "alter table tddl04 drop extra, add extra int default 9"
  echo "-- lectores detenidos"; $DC stop -t 2 obs-1 obs-2 obs-3 2>/dev/null
  altera "alter table tddl04 rename w to v"; altera "alter table tddl04 rename id to idn"; altera "alter table tddl04 alter extra type text using 'e'||extra"
  altera "alter table tddl04 add y date default '2026-01-01'" ; altera "alter table tddl04 drop n" 1
  $DC start obs-1 obs-2 obs-3 2>/dev/null; esperar_slot pg-a go_obs; esperar_slot pg-b go_obs
  wait $e $w; sleep 5; cargadas "recargas terminadas"; hasta "recargas pedidas solas" "select count(*)>0 from carga where motivo like 'esquema%'" t 5
  plano "select 'DATO  '||fuente||' '||tabla||' '||motivo from carga where motivo like 'esquema%' order by id"
  comparar_copia "cambios de esquema"; verificar "cambios de esquema"; }

rechaza() { local e; e=$(plano "$3" 2>&1); [[ $e == *"$2"* ]] && echo "PASS  la BD central rechaza $1" || echo "FAIL  acepto $1: $e"; }
ok()  { [ "$2" = "$3" ] && echo "PASS  $1" || { echo "FAIL  $1: esperaba $3, hay $2"; }; }
hasta() { # $1 texto, $2 consulta al plano, $3 valor, $4 segundos
  local t0; t0=$(date +%s%N); for _ in $(seq $(( ${4:-15} * 5 ))); do [ "$(plano "$2")" = "$3" ] && { echo "PASS  $1 ($(( ($(date +%s%N)-t0)/1000000 )) ms)"; return; }; sleep 0.2; done; echo "FAIL  $1: esperaba $3, hay $(plano "$2")"; }
slot_es() { # $1 bd, $2 t|f, $3 texto
  local t0; t0=$(date +%s%N); for _ in $(seq 75); do [ "$(sql "$1" "select active from pg_replication_slots where slot_name='go_obs'")" = "$2" ] && { echo "PASS  $3 ($(( ($(date +%s%N)-t0)/1000000 )) ms)"; return; }; sleep 0.2; done; echo "FAIL  $3"; }
crudos() { docker exec "$(c kafka)" bash -c "/opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 --topic cdc.crudo --from-beginning --timeout-ms 4000 --isolation-level read_committed 2>/dev/null | grep '^{\"t\":\"C\",\"f\":\"$1\"' | grep -c '\"motor\":'"; }
control() { # cambios de configuracion y caidas del plano de control, siempre con carga
  local APLICADA="select count(*) from estado where grupo='cdc' and estado='LEYENDO' and rev=(select n from revision)"
  carga 40 & local w=$!; sleep 2
  echo "-- perfil compartido y ajuste propio"
  plano "update fuente set ajustes='{\"incluir\":[]}' where fuente='banco-b'"; hasta "ajuste propio aplicado" "$APLICADA" 2
  plano "update perfil set ajustes=ajustes||(select ajustes from perfil where nombre='completo') where nombre='banca'"; hasta "perfil compartido aplicado" "$APLICADA" 2
  sleep 2; [ "$(crudos banco-a)" -gt 0 ] && echo "PASS  banco-a toma el perfil" || echo "FAIL  banco-a no tomo el perfil"; ok "banco-b conserva su ajuste propio" "$(crudos banco-b)" 0
  for m in '{"lote":0}' '{"incluir":["clave"]}' '{"lotes":5}' '{"compresion":null}'; do rechaza "$m" ajustes_validos "update fuente set ajustes='$m' where fuente='banco-a'"; done
  wait $w; carga 80 & w=$!; sleep 3   # las caidas, siempre con carga
  echo "-- cae la cache"; docker kill "$(c cache)" >/dev/null; sleep 1
  plano "update fuente set activa=false where fuente='banco-b'"; slot_es pg-b f "sin cache, la pausa llega por PostgreSQL"
  slot_es pg-a t "sin cache, lo que ya leia sigue leyendo"
  local o; o=$(duenio pg-a); docker restart -t 0 "$(c "$o")" >/dev/null; sleep 9; ok "sin cache no se abre una conexion nueva sin registrar" "$(sql pg-a "select active from pg_replication_slots where slot_name='go_obs'")" f
  docker start "$(c cache)" >/dev/null; plano "update fuente set activa=true where fuente='banco-b'"; slot_es pg-a t "al volver la cache, banco-a arranca"; slot_es pg-b t "y banco-b se reanuda"
  hasta "estado al dia tras volver la cache" "$APLICADA" 2 20
  echo "-- cae una replica del plano de control"; docker kill "$(c control-1)" >/dev/null
  plano "update fuente set ajustes='{\"incluir\":[],\"lote\":20000}' where fuente='banco-b'"; hasta "la otra replica publica y registra" "$APLICADA" 2 20
  echo "-- cae todo el plano de control"; docker kill "$(c control-2)" "$(c cache)" "$(c pg-control)" >/dev/null
  local a b; a=$(sql pg-a "select confirmed_flush_lsn from pg_replication_slots where slot_name='go_obs'"); sleep 6
  b=$(sql pg-a "select active and confirmed_flush_lsn > '$a' from pg_replication_slots where slot_name='go_obs'"); ok "la captura sigue avanzando" "$b" t
  docker start "$(c pg-control)" "$(c cache)" "$(c control-1)" "$(c control-2)" >/dev/null; 
  for _ in $(seq 60); do plano "update fuente set ajustes='{\"incluir\":[],\"lote\":25000}' where fuente='banco-b'" >/dev/null 2>&1 && break; sleep 0.5; done
  hasta "todo vuelve: un cambio nuevo se aplica" "$APLICADA" 2 40
  hasta "el tablero no muestra fuentes desatendidas" "select count(*) from desatendida" 0 15
  kill -0 $w 2>/dev/null && echo "PASS  hubo carga durante todas las caidas" || echo "FAIL  la carga termino antes que las caidas"
  wait $w; plano "select 'DATO  de guardar a aplicar (ms): '||string_agg(n||'='||ms,' ' order by n) from (select h.n, round(extract(epoch from min(e.hora)-h.hora)*1000) ms from historial h join evento e on e.rev=h.n and e.tipo='LEYENDO' where h.tabla in ('perfil','fuente') group by h.n,h.hora) x"
  verificar "control"; }

autocommit() { # cada sentencia es su propia transaccion; el dueño de la fuente muere a mitad de carga
  jv Autocommit casos pg-a
  jv Banco autocommit 40 8 25 & local w=$!; sleep 12; local o; o=$(duenio pg-a); [ -n "$o" ] && echo "mato $o" || echo "FAIL  banco-a sin lector"
  docker kill "$(c "$o")" >/dev/null; docker start "$(c "$o")" >/dev/null
  kill -0 $w 2>/dev/null && echo "PASS  hubo carga durante la muerte" || echo "FAIL  la carga termino antes"
  wait $w; verificar "autocommit"; }

latencia_auto() { $DC stop obs-1 obs-2 obs-3 2>/dev/null; jv Autocommit latencia pg-a; }

latencia() { # deja filas fuera de la verificacion: ejecutar despues de los escenarios anteriores
  $DC stop obs-1 obs-2 obs-3 2>/dev/null; jv Banco latencia pg-a
  docker exec "$(c pg-a)" bash -c 'f=$(ls $PGDATA/log/go*.json); grep "\"user\":\"go_log\"" $f > /tmp/l; echo "log del motor: commits=$(grep -ci "commit" /tmp/l) transacciones_con_numero=$(grep -o "\"txid\":[1-9][0-9]*" /tmp/l | sort -u | wc -l) lineas=$(wc -l < /tmp/l) MB=$(( $(stat -c %s /tmp/l) / 1048576 ))"'; }

cap_obs() { alta cap general go_vol go_vol "$2"; $DC run -d --no-deps --name "go-observador-lab-cap-$1" -e PREFIJO=cap obs-1 >/dev/null 2>&1; }
cap_fin() { docker rm -f $(docker ps -aq --filter name=go-observador-lab-cap-) >/dev/null 2>&1; }
lsn()     { sql "$1" "select pg_current_wal_lsn()"; }
genera()  { # $1 bd, $2 segundos, $3 oltp|masivo -> MB/s generados
  local q="insert into tvol09(a,relleno) values (1, repeat('x',200));"; [ "$3" = masivo ] && q="insert into tvol09(a,relleno) select g, repeat('x',200) from generate_series(1,1000) g;"
  local i; i=$(lsn "$1")
  local r; r=$(docker exec "$(c "$1")" bash -c "echo \"$q\" > /tmp/q.sql; pgbench -h 127.0.0.1 -U postgres -n -c 16 -j 2 -T $2 -f /tmp/q.sql banco 2>/dev/null | grep -E '^tps'")
  echo "$1 $3: $(sql "$1" "select round(pg_wal_lsn_diff(pg_current_wal_lsn(),'$i')/1048576.0/$2,1)") MB/s generados, $r"; }
drena()   { # $1 bd, $2 meta, $3 inicio -> MB/s leidos y confirmados
  while [ "$(sql "$1" "select active from pg_replication_slots where slot_name='go_vol'")" != t ]; do sleep 0.2; done
  local t0; t0=$(date +%s%N)
  for _ in $(seq 600); do [ "$(sql "$1" "select confirmed_flush_lsn >= '$2' from pg_replication_slots where slot_name='go_vol'")" = t ] && break; sleep 0.3; done
  local s=$(( ($(date +%s%N)-t0)/1000000 )); echo "$1: observador leyo $(sql "$1" "select round(pg_wal_lsn_diff('$2','$3')/1048576.0) || ' MB en ' || round($s/1000.0,1) || ' s = ' || round(pg_wal_lsn_diff('$2','$3')/1048576.0/($s/1000.0),1) || ' MB/s'")"; }

capacidad() { # $1 oltp|masivo
  $DC stop obs-1 obs-2 obs-3 2>/dev/null; cap_fin; local F=banco-a=pg-a,banco-b=pg-b
  cap_obs 1 $F; esperar_slot pg-a go_vol; esperar_slot pg-b go_vol
  for n in 1 2; do
    cap_fin; sleep 1; local ia ib; ia=$(lsn pg-a); ib=$(lsn pg-b)
    [ $n = 1 ] && sql pg-a "select pg_create_logical_replication_slot('solo_dec','pgoutput')" >/dev/null
    genera pg-a 8 "$1" & genera pg-b 8 "$1"; wait
    local ma mb; ma=$(lsn pg-a); mb=$(lsn pg-b)
    if [ $n = 1 ]; then # referencia: solo interpretar el log, sin publicar
      local t0; t0=$(date +%s%N); docker exec "$(c pg-a)" pg_recvlogical -h 127.0.0.1 -U postgres -d banco -S solo_dec --start --endpos="$ma" -o proto_version=1 -o publication_names=go_vol -f /dev/null
      local s=$(( ($(date +%s%N)-t0)/1000000 )); echo "pg-a: solo interpretar = $(sql pg-a "select round(pg_wal_lsn_diff('$ma','$ia')/1048576.0/($s/1000.0),1)") MB/s"
      sql pg-a "select pg_drop_replication_slot('solo_dec')" >/dev/null; fi
    echo "-- $n observador(es), 1 CPU cada uno"
    for k in $(seq $n); do cap_obs $k $F; done
    drena pg-a "$ma" "$ia" & drena pg-b "$mb" "$ib"; wait
  done
  cap_fin; for b in pg-a pg-b; do sleep 1; sql $b "select pg_drop_replication_slot('go_vol')" >/dev/null; done; }


tps() { docker exec "$(c pg-a)" bash -c "echo \"insert into tvol09(a,relleno) values (1, repeat('x',200));\" > /tmp/q.sql; pgbench -h 127.0.0.1 -U postgres -n -c 16 -j 2 -T 7 -f /tmp/q.sql banco 2>/dev/null" | awk -v n="$1" '/latency average/{l=$4} /^tps/{printf "%-28s tps=%d latencia=%s ms\n", n, $3, l}'; }
replica() { # mismo trabajo en el principal, cambiando solo quien lee el log
  $DC stop obs-1 obs-2 obs-3 2>/dev/null; cap_fin; $DC --profile replica up -d pg-a-replica 2>/dev/null
  local lista=no; for _ in $(seq 180); do [ "$(sql pg-a-replica 'select pg_is_in_recovery()' 2>/dev/null)" = t ] && lista=si && break; sleep 1; done
  [ $lista = si ] || { echo "FAIL  la replica no arranco"; return 1; }
  cap_obs 1 banco-a=pg-a; esperar_slot pg-a go_vol; cap_fin
  cap_obs 1 banco-a=pg-a-replica; sleep 4; sql pg-a "select pg_log_standby_snapshot()" >/dev/null; esperar_slot pg-a-replica go_vol; cap_fin
  tps calentamiento >/dev/null
  for r in 1 2 3; do
    tps "ronda $r sin lector"
    cap_obs 1 banco-a=pg-a; esperar_slot pg-a go_vol; tps "ronda $r lector en principal"; cap_fin
    cap_obs 1 banco-a=pg-a-replica; esperar_slot pg-a-replica go_vol; tps "ronda $r lector en replica"
    [ $r = 3 ] && { local m; m=$(lsn pg-a); for _ in $(seq 100); do [ "$(sql pg-a-replica "select confirmed_flush_lsn >= '$m' from pg_replication_slots where slot_name='go_vol'")" = t ] && { echo "PASS  el observador alcanzo al principal leyendo desde la replica"; break; }; sleep 0.3; done; }
    cap_fin
  done
  sleep 11; sql pg-a "select pg_drop_replication_slot('go_vol')" >/dev/null; }

fallas() { subir; base; autocommit; credenciales; mata_observador; mata_flink; mata_kafka; zombi; control; retencion; }
cdc() { impacto; esquema; bajar; subir; base; copia; bajar; subir; base; recupera; }   # cada bloque, en un laboratorio limpio
medidas() { latencia_auto; latencia; capacidad oltp; capacidad masivo; replica; }

bajar() { cap_fin; $DC --profile replica --profile rescate down -v 2>&1 | tail -1; rm -rf "$SECRETOS"; }

"$@"
