package com.jofrantoba.go.crypto;

import org.bouncycastle.jce.provider.BouncyCastleProvider;

import javax.crypto.KEM;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Provider;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;

/**
 * Fachada PQC con cripto-agilidad (ADR-017): firmas <b>ML-DSA</b> (FIPS 204) y encapsulado
 * <b>ML-KEM</b> (FIPS 203), seleccionados por {@code algId}. Las claves públicas se intercambian
 * como <b>SPKI</b> (DER). Mismo formato que {@code GoPqc} de .NET: lo que firma o encapsula una
 * plataforma lo verifica o abre la otra.
 *
 * <p>JDK 21 no trae estos algoritmos (llegan en JDK 24), así que los aporta BouncyCastle. El
 * proveedor se usa por instancia: <b>no</b> se registra en la JVM de quien consume la librería.
 */
public final class GoPqc {

    public static final String FIRMA_ML_DSA_65 = "ML-DSA-65";
    public static final String KEM_ML_KEM_768 = "ML-KEM-768";

    private static final Provider BC = new BouncyCastleProvider();

    private GoPqc() {
    }

    public static boolean firmaDisponible() {
        return BC.getService("Signature", FIRMA_ML_DSA_65) != null;
    }

    public static boolean kemDisponible() {
        return BC.getService("KEM", KEM_ML_KEM_768) != null;
    }

    // ---------- Firmas (FIPS 204) ----------

    public static final class ClaveFirma implements AutoCloseable {
        private KeyPair par;

        ClaveFirma(KeyPair par) {
            this.par = par;
        }

        public byte[] clavePublicaSpki() {
            return abierta(par).getPublic().getEncoded();
        }

        public byte[] firmar(byte[] mensaje) {
            KeyPair p = abierta(par);
            return ejecutar("firmar", () -> {
                Signature s = Signature.getInstance(FIRMA_ML_DSA_65, BC);
                s.initSign(p.getPrivate());
                s.update(mensaje);
                return s.sign();
            });
        }

        /** Suelta la clave privada; después no se puede usar. */
        @Override
        public void close() {
            par = null;
        }
    }

    public static ClaveFirma generarClaveFirma(String algId) {
        exigir(FIRMA_ML_DSA_65, algId, "firma");
        return new ClaveFirma(generar(algId));
    }

    /** {@code false} si la firma no corresponde; una clave pública ilegible lanza excepción. */
    public static boolean verificar(String algId, byte[] clavePublicaSpki, byte[] mensaje, byte[] firma) {
        exigir(FIRMA_ML_DSA_65, algId, "firma");
        return ejecutar("verificar", () -> {
            Signature s = Signature.getInstance(algId, BC);
            s.initVerify(publica(algId, clavePublicaSpki));
            s.update(mensaje);
            return s.verify(firma);
        });
    }

    // ---------- KEM (FIPS 203) ----------

    public static final class ClaveKem implements AutoCloseable {
        private KeyPair par;

        ClaveKem(KeyPair par) {
            this.par = par;
        }

        public byte[] claveEncapsulacionSpki() {
            return abierta(par).getPublic().getEncoded();
        }

        public byte[] decapsular(byte[] ciphertext) {
            KeyPair p = abierta(par);
            return ejecutar("decapsular", () ->
                    KEM.getInstance(KEM_ML_KEM_768, BC).newDecapsulator(p.getPrivate())
                            .decapsulate(ciphertext).getEncoded());
        }

        /** Suelta la clave privada; después no se puede usar. */
        @Override
        public void close() {
            par = null;
        }
    }

    /** Resultado de encapsular: el {@code ciphertext} viaja; el {@code secreto} compartido, no. */
    public record Encapsulado(byte[] ciphertext, byte[] secreto) {
    }

    public static ClaveKem generarClaveKem(String algId) {
        exigir(KEM_ML_KEM_768, algId, "KEM");
        return new ClaveKem(generar(algId));
    }

    /** Encapsula contra la clave pública del par. */
    public static Encapsulado encapsular(String algId, byte[] claveEncapsulacionSpki) {
        exigir(KEM_ML_KEM_768, algId, "KEM");
        return ejecutar("encapsular", () -> {
            KEM.Encapsulated e = KEM.getInstance(algId, BC)
                    .newEncapsulator(publica(algId, claveEncapsulacionSpki)).encapsulate();
            return new Encapsulado(e.encapsulation(), e.key().getEncoded());
        });
    }

    // ---------- Comunes ----------

    private static KeyPair generar(String algId) {
        return ejecutar("generar la clave", () -> KeyPairGenerator.getInstance(algId, BC).generateKeyPair());
    }

    private static PublicKey publica(String algId, byte[] spki) throws GeneralSecurityException {
        return KeyFactory.getInstance(algId, BC).generatePublic(new X509EncodedKeySpec(spki));
    }

    private static void exigir(String soportado, String algId, String uso) {
        if (!soportado.equals(algId)) {
            throw new UnsupportedOperationException("algId " + uso + " no soportado: " + algId);
        }
    }

    private static KeyPair abierta(KeyPair par) {
        if (par == null) {
            throw new IllegalStateException("la clave ya fue cerrada");
        }
        return par;
    }

    private interface Operacion<T> {
        T hacer() throws GeneralSecurityException;
    }

    private static <T> T ejecutar(String que, Operacion<T> op) {
        try {
            return op.hacer();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("no se pudo " + que + " (PQC)", e);
        }
    }
}
