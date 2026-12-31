# Un nodo del clúster. Son tres, cada uno en una máquina distinta: el servicio sigue si falta uno.
# Lo propio de cada nodo va en su entorno: BAO_RAFT_NODE_ID, BAO_API_ADDR (https://openbao-1:8200) y BAO_CLUSTER_ADDR (https://openbao-1:8201).
ui           = false
cluster_name = "go"
disable_mlock = true   # lo pide el almacenamiento raft; la máquina debe tener el intercambio (swap) apagado o cifrado

storage "raft" {
  path = "/openbao/file"
  retry_join {
    leader_api_addr     = "https://openbao-1:8200"
    leader_ca_cert_file = "/tls/ca.pem"
  }
  retry_join {
    leader_api_addr     = "https://openbao-2:8200"
    leader_ca_cert_file = "/tls/ca.pem"
  }
  retry_join {
    leader_api_addr     = "https://openbao-3:8200"
    leader_ca_cert_file = "/tls/ca.pem"
  }
}

listener "tcp" {
  address         = "0.0.0.0:8200"
  tls_cert_file   = "/tls/nodo.pem"
  tls_key_file    = "/tls/nodo.key"
  tls_min_version = "tls13"
}
