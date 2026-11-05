package br.ofertasdahora.auth;

import br.ofertasdahora.config.DotEnv;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JWT HS256 igual ao da biblioteca jsonwebtoken do Node (mesma chave JWT_SECRET):
 * quem já estava logado no painel continua logado depois da troca para o Java.
 */
@Component
public class Jwt {
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder D64 = Base64.getUrlDecoder();
    private final ObjectMapper json;

    public Jwt(ObjectMapper json) { this.json = json; }

    private static byte[] chave() {
        String s = DotEnv.get("JWT_SECRET");
        if (s == null) throw new IllegalStateException("JWT_SECRET não definido no .env.");
        return s.getBytes(StandardCharsets.UTF_8);
    }

    public String assina(Map<String, Object> dados, long validadeSegundos) {
        try {
            long agora = System.currentTimeMillis() / 1000;
            Map<String, Object> corpo = new LinkedHashMap<>(dados);
            corpo.put("iat", agora);
            corpo.put("exp", agora + validadeSegundos);
            String cabecalho = B64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            String carga = B64.encodeToString(json.writeValueAsBytes(corpo));
            return cabecalho + "." + carga + "." + B64.encodeToString(hmac(cabecalho + "." + carga));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Conteúdo do token se a assinatura confere e não venceu; senão null. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> confere(String token) {
        try {
            String[] p = token.split("\\.");
            if (p.length != 3) return null;
            Map<String, Object> cab = json.readValue(D64.decode(p[0]), Map.class);
            if (!"HS256".equals(cab.get("alg"))) return null;
            if (!MessageDigest.isEqual(hmac(p[0] + "." + p[1]), D64.decode(p[2]))) return null;
            Map<String, Object> corpo = json.readValue(D64.decode(p[1]), Map.class);
            Object exp = corpo.get("exp");
            if (exp instanceof Number n && n.longValue() < System.currentTimeMillis() / 1000) return null;
            return corpo;
        } catch (Exception e) {
            return null;
        }
    }

    /** Conteúdo sem conferir a assinatura (só para o logout achar a sessão). */
    @SuppressWarnings("unchecked")
    public Map<String, Object> le(String token) {
        try {
            String[] p = token.split("\\.");
            return p.length < 2 ? null : json.readValue(D64.decode(p[1]), Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] hmac(String texto) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(chave(), "HmacSHA256"));
        return mac.doFinal(texto.getBytes(StandardCharsets.UTF_8));
    }
}
