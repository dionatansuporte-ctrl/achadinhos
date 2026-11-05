package br.ofertasdahora.web;

import br.ofertasdahora.auth.Sessoes;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Exige login em /api/** (menos cadastro, login, esqueci a senha e o retorno do Mercado Livre).
 * O usuário logado fica no atributo "user" da requisição (ver Usuario.de).
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {
    private static final Logger log = LoggerFactory.getLogger(AuthInterceptor.class);
    private static final Set<String> LIVRES = Set.of("/api/auth/register", "/api/auth/login", "/api/auth/forgot",
            "/api/auth/reset", "/api/integrations/mercadolivre/callback");
    private final Sessoes sessoes;

    public AuthInterceptor(Sessoes sessoes) { this.sessoes = sessoes; }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        if ("OPTIONS".equals(req.getMethod()) || LIVRES.contains(req.getRequestURI())) return true;
        String h = req.getHeader("Authorization");
        String token = h != null && h.startsWith("Bearer ") ? h.substring(7) : null;
        Optional<Map<String, Object>> u;
        try {
            u = sessoes.usuarioDoToken(token);
        } catch (RuntimeException e) {
            // Banco fora do ar (ou reiniciando) não é login inválido: 503 faz o painel esperar em vez de deslogar.
            log.warn("[login] não deu para conferir a sessão: {}", e.getMessage());
            return erro(res, 503, "O sistema está se reconectando ao banco de dados. Tente de novo em alguns segundos.");
        }
        if (u.isEmpty()) return erro(res, 401, "Não autenticado.");
        req.setAttribute("user", u.get());
        return true;
    }

    private static boolean erro(HttpServletResponse res, int status, String msg) throws Exception {
        res.setStatus(status);
        res.setContentType("application/json");
        res.setCharacterEncoding(StandardCharsets.UTF_8.name());
        res.getWriter().write("{\"error\":\"" + msg.replace("\"", "\\\"") + "\"}");
        return false;
    }
}
