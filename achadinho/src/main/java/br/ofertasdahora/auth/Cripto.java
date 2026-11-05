package br.ofertasdahora.auth;

import br.ofertasdahora.config.DotEnv;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Segredos guardados no banco (credenciais das lojas, tokens): AES-256-GCM com TOKEN_ENCRYPTION_KEY,
 * no mesmo formato do Node ("iv.tag.dados" em base64), para ler o que já está gravado.
 */
public final class Cripto {
    private static final SecureRandom RANDOM = new SecureRandom();
    private Cripto() {}

    private static SecretKeySpec chave() {
        String raw = DotEnv.get("TOKEN_ENCRYPTION_KEY");
        if (raw == null) throw new IllegalStateException("TOKEN_ENCRYPTION_KEY não configurada.");
        byte[] k = Base64.getDecoder().decode(raw);
        if (k.length != 32) throw new IllegalStateException("TOKEN_ENCRYPTION_KEY deve ser base64 de 32 bytes.");
        return new SecretKeySpec(k, "AES");
    }

    public static String cifra(String valor) {
        try {
            byte[] iv = new byte[12];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, chave(), new GCMParameterSpec(128, iv));
            byte[] saida = c.doFinal(valor.getBytes(StandardCharsets.UTF_8));
            // O Java junta a tag (16 bytes) no fim; o Node guarda separado.
            int n = saida.length - 16;
            byte[] dados = java.util.Arrays.copyOfRange(saida, 0, n);
            byte[] tag = java.util.Arrays.copyOfRange(saida, n, saida.length);
            Base64.Encoder b = Base64.getEncoder();
            return b.encodeToString(iv) + "." + b.encodeToString(tag) + "." + b.encodeToString(dados);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Não consegui criptografar: " + e.getMessage(), e);
        }
    }

    public static String decifra(String valor) {
        String[] p = valor.split("\\.");
        if (p.length != 3) throw new IllegalArgumentException("Segredo criptografado inválido.");
        try {
            Base64.Decoder d = Base64.getDecoder();
            byte[] iv = d.decode(p[0]), tag = d.decode(p[1]), dados = d.decode(p[2]);
            byte[] junto = new byte[dados.length + tag.length];
            System.arraycopy(dados, 0, junto, 0, dados.length);
            System.arraycopy(tag, 0, junto, dados.length, tag.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, chave(), new GCMParameterSpec(tag.length * 8, iv));
            return new String(c.doFinal(junto), StandardCharsets.UTF_8);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Não consegui abrir o segredo: " + e.getMessage(), e);
        }
    }
}
