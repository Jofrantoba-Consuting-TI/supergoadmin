"""Medianas de la medicion formal. Uso: python resumen.py archivo..."""
import collections
import statistics as st
import sys

g = collections.defaultdict(list)
for f in sys.argv[1:]:
    for l in open(f, encoding="utf-8", errors="replace"):
        x = l.strip().split(";")
        if x[0] == "IMPACTO":
            g["impacto tps", x[2]].append([float(x[3])])
        elif x[0] == "MEDIDA" and x[1] == "retraso":
            ok = abs(float(x[4]) / float(x[2]) - 1) <= 0.2  # misma regla para todos: se alcanzo el ritmo pedido
            g["retraso p50/p99/max ms" if ok else "DESCARTADA (ritmo no alcanzado)", x[2], x[3]].append([float(v[4:]) for v in x[12:15]])
        elif x[0] == "MEDIDA" and x[1].startswith("caida"):
            g["s/perdidos/repetidos", x[1], x[3]].append([float(x[6]), int(x[8]), int(x[9])])
        elif x[0] == "MEDIDA":
            g["cambios_s/MB_s/cpu_s_por_millon/perdidos+repetidos", x[1], x[2] + " cpu", x[3]].append(
                [float(x[4]), float(x[5]), float(x[-1].split("=")[1]), int(x[8]) + int(x[9])])
for k, v in sorted(g.items()):
    c = list(zip(*v))
    print(*k, f"n={len(v)}", "mediana", [round(st.median(i), 1) for i in c], "rango 1.a col", [min(c[0]), max(c[0])], "max", [max(i) for i in c])
