package com.jofrantoba.go.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.bouncycastle.crypto.params.MLDSAParameters;
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters;
import org.bouncycastle.crypto.params.MLKEMParameters;
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters;
import org.bouncycastle.crypto.util.PrivateKeyInfoFactory;
import org.bouncycastle.crypto.util.SubjectPublicKeyInfoFactory;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.Security;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

import static org.junit.jupiter.api.Assertions.*;

/** PQC en Java (ADR-017) e interoperabilidad con .NET por vectores compartidos. */
class GoPqcTest {

    private static final byte[] MSG = "licencia-SGA2:empresa-a".getBytes(StandardCharsets.UTF_8);

    @Test
    void firma_verifica_y_rechaza_lo_alterado() {
        assertTrue(GoPqc.firmaDisponible());
        try (var k = GoPqc.generarClaveFirma(GoPqc.FIRMA_ML_DSA_65);
             var otra = GoPqc.generarClaveFirma(GoPqc.FIRMA_ML_DSA_65)) {
            byte[] firma = k.firmar(MSG);
            assertEquals(3309, firma.length, "tamaño FIPS 204");
            assertTrue(verificar(k.clavePublicaSpki(), MSG, firma));
            assertFalse(verificar(k.clavePublicaSpki(), "ALTERADA".getBytes(StandardCharsets.UTF_8), firma));
            assertFalse(verificar(otra.clavePublicaSpki(), MSG, firma), "clave de otro");
            byte[] mala = firma.clone();
            mala[100] ^= 1;
            assertFalse(verificar(k.clavePublicaSpki(), MSG, mala));
            assertFalse(verificar(k.clavePublicaSpki(), MSG, new byte[10]), "tamaño incorrecto");
        }
    }

    @Test
    void kem_comparte_el_secreto_y_solo_con_la_clave_correcta() {
        assertTrue(GoPqc.kemDisponible());
        try (var k = GoPqc.generarClaveKem(GoPqc.KEM_ML_KEM_768);
             var otra = GoPqc.generarClaveKem(GoPqc.KEM_ML_KEM_768)) {
            var e = GoPqc.encapsular(GoPqc.KEM_ML_KEM_768, k.claveEncapsulacionSpki());
            assertEquals(1088, e.ciphertext().length, "tamaño FIPS 203");
            assertEquals(32, e.secreto().length);
            assertArrayEquals(e.secreto(), k.decapsular(e.ciphertext()));
            assertFalse(java.util.Arrays.equals(e.secreto(), otra.decapsular(e.ciphertext())));
            assertThrows(RuntimeException.class, () -> k.decapsular(new byte[10]));
        }
    }

    @Test
    void alg_no_soportado_clave_cerrada_y_clave_ilegible_fallan() {
        assertThrows(UnsupportedOperationException.class, () -> GoPqc.generarClaveFirma("ML-DSA-44"));
        assertThrows(UnsupportedOperationException.class, () -> GoPqc.verificar("RSA", new byte[0], MSG, new byte[0]));
        assertThrows(UnsupportedOperationException.class, () -> GoPqc.generarClaveKem("ML-KEM-512"));
        assertThrows(UnsupportedOperationException.class, () -> GoPqc.encapsular(null, new byte[0]));
        assertThrows(IllegalStateException.class, () -> verificar(new byte[] {1, 2, 3}, MSG, new byte[3309]));

        var f = GoPqc.generarClaveFirma(GoPqc.FIRMA_ML_DSA_65);
        f.close();
        assertThrows(IllegalStateException.class, () -> f.firmar(MSG));
        var k = GoPqc.generarClaveKem(GoPqc.KEM_ML_KEM_768);
        k.close();
        assertThrows(IllegalStateException.class, () -> k.decapsular(new byte[1088]));
    }

    @Test
    void no_registra_el_proveedor_en_la_jvm() {
        assertTrue(GoPqc.firmaDisponible());
        assertNull(Security.getProvider("BC"));
    }

    /** Misma semilla → misma SPKI que .NET; y lo que produjo .NET se verifica y se abre aquí. */
    @Test
    void interoperabilidad_con_dotnet() throws Exception {
        File file = new File(System.getProperty("go.vectors.pqc", "../vectors/go-pqc-1-vectors.json"));
        ObjectMapper om = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        JsonNode raiz = om.readTree(file);
        String antes = raiz.toString();

        ObjectNode f = (ObjectNode) raiz.get("firma");
        byte[] msg = f.get("mensaje_utf8").asText().getBytes(StandardCharsets.UTF_8);
        var dsa = new MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_65, hex(f, "semilla_hex"));
        try (var clave = new GoPqc.ClaveFirma(par(GoPqc.FIRMA_ML_DSA_65,
                PrivateKeyInfoFactory.createPrivateKeyInfo(dsa).getEncoded(),
                SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(dsa.getPublicKeyParameters()).getEncoded()))) {
            fijarOComparar(f, "spki_hex", clave.clavePublicaSpki());
            if (pendiente(f, "firma_java_hex")) {
                f.put("firma_java_hex", GoSym1.toHex(clave.firmar(msg)));
            }
            for (String de : new String[] {"firma_java_hex", "firma_dotnet_hex"}) {
                if (!pendiente(f, de)) {
                    assertTrue(verificar(clave.clavePublicaSpki(), msg, hex(f, de)), de);
                }
            }
        }

        ObjectNode k = (ObjectNode) raiz.get("kem");
        var kem = new MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, hex(k, "semilla_hex"));
        try (var clave = new GoPqc.ClaveKem(par(GoPqc.KEM_ML_KEM_768,
                PrivateKeyInfoFactory.createPrivateKeyInfo(kem).getEncoded(),
                SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(kem.getPublicKeyParameters()).getEncoded()))) {
            fijarOComparar(k, "spki_hex", clave.claveEncapsulacionSpki());
            if (pendiente(k, "ciphertext_java_hex")) {
                var e = GoPqc.encapsular(GoPqc.KEM_ML_KEM_768, hex(k, "spki_hex"));
                k.put("ciphertext_java_hex", GoSym1.toHex(e.ciphertext()));
                k.put("secreto_java_hex", GoSym1.toHex(e.secreto()));
            }
            for (String de : new String[] {"java", "dotnet"}) {
                if (!pendiente(k, "ciphertext_" + de + "_hex")) {
                    assertArrayEquals(hex(k, "secreto_" + de + "_hex"),
                            clave.decapsular(hex(k, "ciphertext_" + de + "_hex")), de);
                }
            }
        }
        if (!raiz.toString().equals(antes)) {
            om.writeValue(file, raiz);
        }
    }

    private static KeyPair par(String alg, byte[] pkcs8, byte[] spki) throws Exception {
        KeyFactory kf = KeyFactory.getInstance(alg, new BouncyCastleProvider());
        return new KeyPair(kf.generatePublic(new X509EncodedKeySpec(spki)),
                kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8)));
    }

    private static boolean pendiente(JsonNode n, String campo) {
        return "GENERAR".equals(n.get(campo).asText());
    }

    private static byte[] hex(JsonNode n, String campo) {
        return GoSym1.fromHex(n.get(campo).asText());
    }

    private static void fijarOComparar(ObjectNode n, String campo, byte[] valor) {
        if (pendiente(n, campo)) {
            n.put(campo, GoSym1.toHex(valor));
        } else {
            assertEquals(n.get(campo).asText(), GoSym1.toHex(valor), campo);
        }
    }

    private static boolean verificar(byte[] spki, byte[] msg, byte[] firma) {
        return GoPqc.verificar(GoPqc.FIRMA_ML_DSA_65, spki, msg, firma);
    }
}
