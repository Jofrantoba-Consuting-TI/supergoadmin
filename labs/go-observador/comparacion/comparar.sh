#!/usr/bin/env bash
# Uso: bash comparar.sh subir | velocidad <carga> <rondas> <cpus> <sistema...> | retraso <tps> <sistema...>
#        | caida pequenas|masiva <sistema...> | impacto <rondas> <sistema...> | bajar
#   carga: pequenas | masiva | financiera     sistema: go | go-completo | go-v1 | go-v2 | dbz | dbz-<variante>
set -uo pipefail
cd "$(dirname "$0")"
export MSYS_NO_PATHCONV=1
P=go-cdc-comparacion; RAIZ=$(cd .. && pwd -W 2>/dev/null || pwd)
CP='/lab/lab.jar:/opt/flink/lib/*'; PKG=com.jofrantoba.go.lab.observador
BOVEDA=$P-openbao-1; . ../boveda.sh
mkdir -p ../evidencia/comparacion; EV=../evidencia/comparacion

plano() { docker exec $P-pg-control-1 psql -h 127.0.0.1 -U postgres -d plano -Atqc "$1"; }
sql()   { docker exec $P-pg-1 psql -h 127.0.0.1 -U postgres -d banco -Atqc "$1"; }
topicos() { # crea "nombre:particiones" en una sola JVM
  local g=""; for t in "$@"; do g+="/opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --create --topic ${t%%:*} --partitions ${t##*:} --config message.timestamp.type=LogAppendTime >/dev/null & "; done
  docker exec $P-kafka-1 bash -c "$g wait"; }
medir() { docker exec -e KAFKA=kafka:9092 -e ESPERA="${ESPERA:-60}" $P-banco-1 java -Xmx800m -cp "$CP" $PKG.Medidor "$@" 2>&1 | grep -E '^MEDIDA|Exception'; }
cpu()   { # microsegundos de CPU del contenedor: cgroup v2 (cpu.stat) o v1 (cpuacct.usage, en ns; Docker Desktop con WSL2)
  docker exec "$1" sh -c 'if [ -r /sys/fs/cgroup/cpu.stat ]; then awk "/usage_usec/{print \$2}" /sys/fs/cgroup/cpu.stat;
    else awk "{printf \"%d\", \$1/1000}" /sys/fs/cgroup/cpuacct/cpuacct.usage; fi' 2>/dev/null; }

limpiar() { # restos de una corrida interrumpida: carga, medidor, lectores y slots de este laboratorio
  docker exec $P-pg-1 bash -c 'p=$(pidof pgbench) && kill $p; sleep 0.5; true'; docker restart -t 0 $P-banco-1 >/dev/null
  local l; l=$(docker ps -aq --filter "name=$P-lector-"); [ -n "$l" ] && docker rm -f $l >/dev/null; sleep 1
  sql "select pg_drop_replication_slot(slot_name) from pg_replication_slots where not active and slot_name not like 'base%'" >/dev/null; }

subir() { boveda_testigos; docker compose up -d --wait pg kafka pg-control && docker compose up -d cache openbao banco
  sql "create role go_observador login replication; grant usage on schema legado to go_observador; grant select on all tables in schema public to go_observador" # solo para Debezium y versiones anteriores
  boveda_lista; boveda_bd $P-pg-1 pg banco; boveda_bd $P-pg-control-1 pg-control plano; boveda_rol cdc-pg pg rol_observador 1h REPLICATION
  boveda_rol plano-control pg-control rol_control 24h; boveda_rol plano-datos pg-control rol_datos 1h; docker compose up -d control-1
  sql "alter system set max_slot_wal_keep_size='16GB'"; sql "select pg_reload_conf(), nextval('tvol09_id_seq'), nextval('tmov01_id_seq')" >/dev/null; }
bajar() { docker rm -f $(docker ps -aq --filter "name=$P-lector-") >/dev/null 2>&1; docker compose down -v 2>&1 | tail -1; rm -rf "$SECRETOS"; }

guion() { # escribe el guion de pgbench de cada carga
  case $1 in
    pequenas)   echo "insert into tvol09(a,relleno) values (1, repeat('x',200));" ;;
    masiva)     echo "insert into tvol09(a,relleno) select g, repeat('x',200) from generate_series(1,1000) g;" ;;
    financiera) printf '%s\n' '\set c random(1,200)' '\set q random(1,500)' "begin;" "insert into tmov01(tipo,ncre,ncuo,imp,mon,ref) values ('07',:c,:q,350,'PEN','pago de cuota');" \
                "update tcta02 set sal=sal-350 where ncta=:c;" "update tcro05 set est='C' where ncre=:c and ncuo=:q;" "commit;" ;;
    ritmo)      echo "insert into tvol09(a,relleno) values (1, 'hora='||(extract(epoch from clock_timestamp())*1000)::text||';');" ;;
  esac | docker exec -i $P-pg-1 bash -c "cat > /tmp/$1.sql"; }
pgb() { docker exec -e PGOPTIONS="${PGO:-}" $P-pg-1 pgbench -h 127.0.0.1 -U postgres -n "${@:2}" -f "/tmp/$1.sql" banco 2>/dev/null; }

tramo() { # REUSAR=1 repite sobre el ultimo tramo de log generado
  local f=$EV/tramo-$1.env; if [ "${REUSAR:-0}" = 1 ]; then . "$f"; else generar "$1"; declare -p T PUB CAMBIOS MIN MAX FILAS BYTES > "$f"; sed -i 's/^declare -- //' "$f"; fi; }
generar() { # deja un tramo de log fijo y el slot "base" al inicio; define T PUB CAMBIOS MIN MAX FILAS BYTES
  guion "$1"; T=tvol09; PUB=go_vol; local k=1 arg
  case $1 in pequenas) arg="-c 16 -j 4 -t 90000";; masiva) arg="-c 8 -j 4 -t 375";; financiera) arg="-c 16 -j 4 -t 35000"; T=tmov01; PUB=go_pub; k=3;; esac
  sin_retencion
  sql checkpoint >/dev/null; sql "select pg_create_logical_replication_slot('base_$1','pgoutput')" >/dev/null
  local m0 i; m0=$(sql "select last_value from ${T}_id_seq"); i=$(sql "select pg_current_wal_lsn()")
  PGO="-c synchronous_commit=off" pgb "$1" $arg >/dev/null   # solo acelera la preparacion: el log contiene lo mismo
  IFS='|' read -r MIN MAX FILAS <<<"$(sql "select min(id),max(id),count(*) from $T where id>$m0")"; CAMBIOS=$((FILAS*k))
  BYTES=$(sql "select pg_wal_lsn_diff(pg_current_wal_lsn(),'$i')::bigint")
  echo "# $1: $FILAS filas, $CAMBIOS cambios, $((BYTES/1048576)) MB de log"; }

lanzar() { # $1 sistema, $2 id de corrida, $3 cpus, $4 slot, $5 publicacion -> define TOPICOS y L
  L=$P-lector-$2
  if [[ $1 == go* ]]; then
    local pausa=3000 ventana=32768; [[ $1 == go-p* ]] && { pausa=${1#go-p}; pausa=${pausa%w*}; ventana=${1##*w}; }   # go-p1000w65536: pausa en us y ventana en bytes
    local jar=target; [[ $1 == go-v[12] ]] && jar=target-${1#go-}
    local perfil=general; [[ $1 == go-completo ]] && perfil=completo   # completo: mismos datos que Debezium dentro de cada cambio
    plano "begin; insert into grupo values ('$2'); insert into fuente(grupo,fuente,empresa,particion,perfil,host,base,credencial,slot,publicacion,ajustes) values ('$2','banco','demo',0,'$perfil','pg','banco','openbao:database/creds/cdc-pg','$4','$5','{\"ventana\":$ventana,\"pausa_us\":$pausa}'); commit"
    TOPICOS=$2.crudo; topicos "$2.crudo:6" "$2.fuentes:1" "$2.posiciones:1" "$2.esquemas:1"
    docker run -d --name "$L" --network ${P}_default --cpus "$3" -m 1g -v "$RAIZ/$jar:/lab:ro" -v "$RAIZ/secretos/observador:/secretos/token:ro" -e KAFKA=kafka:9092 -e PREFIJO="$2" -e SLOT="$4" -e PUBLICACION="$5" \
      -e PAUSA_US="$pausa" -e VENTANA="$ventana" -e CACHE=cache:6379 -e PLANO_BD=pg-control:5432/plano -e FUENTES=banco=pg --entrypoint java flink:2.2.2-java21 -Xmx640m ${GO_JVM:-} -cp "$CP" $PKG.Observador >/dev/null
  else
    local tb=public.tvol09 t; [ "$5" = go_pub ] && tb=public.tmov01,public.tcta02,public.tcro05
    TOPICOS=""; local crear=(); for t in ${tb//,/ }; do TOPICOS+="${TOPICOS:+,}$2.$t"; crear+=("$2.$t:6"); done; topicos "${crear[@]}"
    docker run -d --name "$L" --network ${P}_default --cpus "$3" -m "${MEM:-1g}" -e BOOTSTRAP_SERVERS=kafka:9092 -e GROUP_ID="$2" -e CONFIG_STORAGE_TOPIC="$2.c" -e OFFSET_STORAGE_TOPIC="$2.o" -e STATUS_STORAGE_TOPIC="$2.s" \
      -e CONNECT_CONFIG_STORAGE_REPLICATION_FACTOR=1 -e CONNECT_OFFSET_STORAGE_REPLICATION_FACTOR=1 -e CONNECT_STATUS_STORAGE_REPLICATION_FACTOR=1 -e CONNECT_OFFSET_STORAGE_PARTITIONS=1 \
      -e CONNECT_EXACTLY_ONCE_SOURCE_SUPPORT=enabled -e CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS="${DEMORA:-0}" -e CONNECT_PLUGIN_DISCOVERY=SERVICE_LOAD -e HEAP_OPTS="${HEAP:--Xmx640m}" -e LOG_LEVEL=WARN \
      -e KEY_CONVERTER=org.apache.kafka.connect.json.JsonConverter -e VALUE_CONVERTER=org.apache.kafka.connect.json.JsonConverter -e CONNECT_KEY_CONVERTER_SCHEMAS_ENABLE=false -e CONNECT_VALUE_CONVERTER_SCHEMAS_ENABLE=false \
      quay.io/debezium/connect:3.8.0.Final >/dev/null
    for _ in $(seq 120); do docker exec "$L" curl -sf localhost:8083/connectors >/dev/null 2>&1 && break; sleep 0.5; done
    local extra=""; [ -f "variantes/$1.json" ] && extra=",$(tr -d '\n' < "variantes/$1.json")"
    CFG="{\"connector.class\":\"io.debezium.connector.postgresql.PostgresConnector\",\"tasks.max\":\"1\",\"exactly.once.support\":\"required\",\"database.hostname\":\"pg\",\"database.port\":\"5432\",\"database.user\":\"go_observador\",\"database.password\":\"\",\"database.dbname\":\"banco\",\"topic.prefix\":\"$2\",\"plugin.name\":\"pgoutput\",\"slot.name\":\"$4\",\"publication.name\":\"$5\",\"publication.autocreate.mode\":\"disabled\",\"table.include.list\":\"$tb\",\"snapshot.mode\":\"no_data\"$extra}"
    registrar; fi; }
registrar() { for _ in $(seq 40); do docker exec "$L" curl -sf -X PUT -H 'Content-Type: application/json' -d "$CFG" localhost:8083/connectors/c/config >/dev/null 2>&1 && return; sleep 0.5; done; echo "FALLO registrar"; docker exec "$L" curl -s -X PUT -H 'Content-Type: application/json' -d "$CFG" localhost:8083/connectors/c/config | head -c 600; exit 1; }

velocidad() { # carga rondas cpus sistemas...
  local carga=$1 rondas=$2 cpus=$3; shift 3; local s=("$@") out=$EV/velocidad.csv
  tramo "$carga"
  for r in $(seq "$rondas"); do
    for ((k=0;k<${#s[@]};k++)); do
      local x=${s[$(( (r%2) ? k : ${#s[@]}-1-k ))]} id; id=r$(date +%s)
      sql "select pg_copy_logical_replication_slot('base_$carga','$id')" >/dev/null || exit 1
      lanzar "$x" "$id" "$cpus" "$id" "$PUB"
      local m; m=$(medir "$carga;$cpus;$x" "$TOPICOS" "$T" "$MIN" "$MAX" "$FILAS" "$CAMBIOS" "$BYTES")
      local u; u=$(cpu "$L"); m="$m;cpu_s_por_millon=$(awk -v u="${u:-0}" -v c="$CAMBIOS" 'BEGIN{printf "%.1f", u/c}')"
      echo "$m"; echo "$m" >> $out
      [[ $m == *MEDIDA* && $(cut -d';' -f9 <<<"$m") = 0 ]] || docker logs "$L" 2>&1 | grep -iE 'error|exception|caused|REINTENTO' | tail -5
      docker rm -f "$L" >/dev/null
      for _ in $(seq 20); do sql "select pg_drop_replication_slot('$id')" >/dev/null 2>&1; [ "$(sql "select count(*) from pg_replication_slots where slot_name='$id'")" = 0 ] && break; sleep 0.5; done
      borrar_topicos "$id"
    done
  done; }

vivo() { # $1 sistema: slot nuevo y lector ya leyendo; define ID
  ID=v$(date +%s); T=tvol09; sql "select pg_create_logical_replication_slot('$ID','pgoutput')" >/dev/null; lanzar "$1" "$ID" 2 "$ID" go_vol
  for _ in $(seq 120); do [ "$(sql "select active from pg_replication_slots where slot_name='$ID'")" = t ] && break; sleep 0.3; done; sleep 2; }
borrar_topicos() { plano "delete from grupo where nombre='$1'"; docker exec $P-kafka-1 /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --delete --topic "$1.*" >/dev/null; }
revisar() { # si faltan cambios tras una caida, guarda el estado y vuelve a contar: atasco no es lo mismo que perdida
  [ "$(cut -d';' -f9 /tmp/m.$$)" = 0 ] && return
  echo "DIAGNOSTICO $L: slot=$(sql "select active,restart_lsn,confirmed_flush_lsn,pg_current_wal_lsn(),pg_wal_lsn_diff(pg_current_wal_lsn(),confirmed_flush_lsn) from pg_replication_slots where slot_name='$ID'")"
  sql "select pid,state,wait_event_type,wait_event,now()-backend_start from pg_stat_activity where backend_type='walsender'"
  for t in ${TOPICOS//,/ }; do docker exec $P-kafka-1 sh -c "for i in read_uncommitted read_committed; do echo \$i; /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server kafka:9092 --topic $t | tr '\n' ' '; done; /opt/kafka/bin/kafka-transactions.sh --bootstrap-server kafka:9092 list | grep -v Empty | head"; done
  docker logs "$L" > "$EV/diag-$L.log" 2>&1; docker logs --timestamps "$L" 2>&1 | grep -E 'WARN|ERROR|Exception|Searching|resume|position' | tail -25 | cut -c1-260; }
soltar() { docker rm -f "$L" >/dev/null; borrar_topicos "$ID"; for _ in $(seq 20); do sql "select pg_drop_replication_slot('$ID')" >/dev/null 2>&1; [ "$(sql "select count(*) from pg_replication_slots where slot_name='$ID'")" = 0 ] && break; sleep 0.5; done; }
rango() { FILAS=$1; MIN=$(( $(sql "select last_value from tvol09_id_seq") + 1 )); MAX=$((MIN+FILAS-1)); }

estable() { # el disco del equipo se frena a ratos: esperar a que la BD rinda normal, igual para todos
  for _ in $(seq 40); do [ "$(pgb pequenas -c 16 -j 4 -T 2 | awk '/^tps/{printf "%d",$3}')" -ge 11000 ] && return; sleep 10; done; echo "AVISO: BD lenta"; }

retraso() { # retraso desde la BD hasta un consumidor, a ritmo constante durante 15 s
  sin_retencion; local tps=$1 m; shift; guion ritmo; guion pequenas
  for x in "$@"; do estable; vivo "$x"; pgb ritmo -c 20 -j 4 -t $((tps/5)) -R "$tps" >/dev/null # calienta 4 s
    rango $((tps*15)); medir "retraso;$tps;$x" "$TOPICOS" tvol09 "$MIN" "$MAX" "$FILAS" "$FILAS" 1 > /tmp/m.$$ & local w=$!
    sleep 2; pgb ritmo -c 20 -j 4 -t $((tps*3/4)) -R "$tps" >/dev/null; wait $w; tee -a $EV/retraso.csv < /tmp/m.$$; rm -f /tmp/m.$$; soltar; done; }

caida() { # $1 pequenas|masiva: mata el proceso a mitad de carga
  sin_retencion; local carga=$1 filas=60000 muertes="6 6"; shift; [ $carga = masiva ] && { filas=3000000; muertes="${MUERTES:-2 5 5}"; }
  guion "$carga"
  for x in "$@"; do vivo "$x"; rango $filas; ESPERA="${ESPERA:-40}" medir "caida-$carga;2;$x" "$TOPICOS" tvol09 "$MIN" "$MAX" $filas $filas 1 8 > /tmp/m.$$ & local w=$!
    if [ $carga = masiva ]; then pgb masiva -c 6 -j 2 -t 500 >/dev/null & else pgb pequenas -c 10 -j 2 -t 6000 -R 3000 >/dev/null & fi; local c=$!
    for s in $muertes; do sleep "$s"; docker kill "$L" >/dev/null; docker start "$L" >/dev/null; done; wait $c $w; tee -a $EV/caida.csv < /tmp/m.$$; revisar; rm -f /tmp/m.$$; soltar; done; }

leyendo() { for _ in $(seq 200); do [ "$(sql "select active from pg_replication_slots where slot_name='$ID'")" = t ] && return; sleep 0.2; done; echo "AVISO: no volvio a leer"; }
caida_grande() { # muere dos veces a mitad de transacciones de 500 000 filas ya acumuladas
  sin_retencion
  for x in "$@"; do vivo "$x"; docker kill "$L" >/dev/null; rango 3000000
    for _ in 1 2 3 4 5 6; do sql "insert into tvol09(a,relleno) select g, repeat('x',200) from generate_series(1,500000) g" >/dev/null; done
    ESPERA="${ESPERA:-60}" medir "caida-grande;2;$x" "$TOPICOS" tvol09 "$MIN" "$MAX" 3000000 3000000 1 8 > /tmp/m.$$ & local w=$!
    docker start "$L" >/dev/null
    for _ in 1 2; do leyendo; sleep "${ESPERO:-2}"; docker kill "$L" >/dev/null; sleep 1; docker start "$L" >/dev/null; done
    wait $w; tee -a $EV/caida.csv < /tmp/m.$$; revisar; rm -f /tmp/m.$$; soltar; done; }

sin_retencion() { # cada prueba empieza igual: sin slots, con las tablas de carga vacias y sin limpiezas pendientes
  sql "select pg_drop_replication_slot(slot_name) from pg_replication_slots where not active" >/dev/null; sql "truncate tvol09, tmov01" >/dev/null; sql "vacuum tcta02, tcro05" >/dev/null; sql checkpoint >/dev/null; }

impacto() { # transacciones por segundo de la BD segun quien la lee
  sin_retencion; local rondas=$1; shift; local s=(nadie "$@"); guion pequenas; pgb pequenas -c 16 -j 4 -T 5 >/dev/null
  for r in $(seq "$rondas"); do for ((k=0;k<${#s[@]};k++)); do local x=${s[$(( (k+r)%${#s[@]} ))]}
    [ "$x" = nadie ] || vivo "$x"; echo "IMPACTO;$r;$x;$(pgb pequenas -c 16 -j 4 -T 8 | awk '/^tps/{printf "%d",$3}')" | tee -a $EV/impacto.csv; [ "$x" = nadie ] || soltar; done; done; }

formal() { # medicion completa: cerca de una hora, en serie a proposito
  for c in pequenas masiva financiera; do bash comparar.sh velocidad $c 3 2 go dbz-b dbz; done
  bash comparar.sh velocidad financiera 1 1 go dbz-b
  for c in pequenas masiva financiera; do MEM=2g HEAP="-Xms1500m -Xmx1500m" bash comparar.sh velocidad $c 1 4 dbz-b; done
  for t in 1000 5000 10000; do bash comparar.sh retraso $t go dbz-l dbz-l go go dbz-l; done
  for c in pequenas masiva; do bash comparar.sh caida $c go dbz-b go dbz-b; done
  ESPERO=2.7 bash comparar.sh caida_grande go dbz-b; ESPERO=4.1 bash comparar.sh caida_grande go dbz-b
  bash comparar.sh impacto 4 go dbz-b; }

equivalente() { # SPK-07 §4 bis: mismo contenido en cada cambio. En serie a proposito, unos 30 minutos
  for c in pequenas masiva financiera; do bash comparar.sh velocidad $c 3 2 go-completo dbz-b go; done
  for t in 1000 5000 10000; do bash comparar.sh retraso $t go-completo dbz-l go dbz-l go-completo go go-completo dbz-l go; done
  for c in pequenas masiva; do bash comparar.sh caida $c go-completo dbz-b go-completo dbz-b; done
  ESPERO=2.7 bash comparar.sh caida_grande go-completo dbz-b; ESPERO=4.1 bash comparar.sh caida_grande go-completo dbz-b
  bash comparar.sh impacto 4 go-completo dbz-b; }

case ${1:-} in velocidad|retraso|caida|caida_grande|impacto) # dos mediciones a la vez se falsean entre si
  mkdir "$EV/.midiendo" 2>/dev/null || { echo "FAIL  ya hay una medicion en curso ($EV/.midiendo)"; exit 1; }; trap 'rmdir "$EV/.midiendo"' EXIT; limpiar;; esac
"$@"
