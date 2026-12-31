# OpenBao Agent junto a cada aplicación: renueva su certificado con el certificado que ya tiene.
# Ejemplo para prod / tiendapay / pagos-api. El primer certificado se obtiene con `pki.sh primer-secreto`.
# Certificado y clave salen de UN solo pedido: con una plantilla por archivo no harían pareja.
vault {
  address = "https://openbao:8200"
  ca_cert = "/identidad/openbao-ca.pem"
}

auto_auth {
  method "cert" {
    config = {
      name        = "prod.tiendapay.pagos-api"
      client_cert = "/identidad/svid.pem"
      client_key  = "/identidad/svid_key.pem"
      ca_cert     = "/identidad/openbao-ca.pem"
      reload      = true
    }
  }
}

template {
  destination = "/identidad/renovado"
  contents    = <<-T
    {{- with secret "pki_prod/issue/prod.tiendapay.pagos-api" "common_name=prod.tiendapay.pagos-api" "uri_sans=spiffe://prod.supergoadmin.io/tiendapay/pagos-api" "exclude_cn_from_sans=true" "private_key_format=pkcs8" -}}
    {{ .Data.serial_number }}
    {{- .Data.private_key | writeToFile "/identidad/svid_key.pem" "" "" "0600" }}
    {{- printf "%s\n%s\n" .Data.certificate .Data.issuing_ca | writeToFile "/identidad/svid.pem" "" "" "0644" }}
    {{- end -}}
  T
}
