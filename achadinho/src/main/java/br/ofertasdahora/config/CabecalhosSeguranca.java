package br.ofertasdahora.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Cabeçalhos de segurança em todas as respostas:
 *  - o painel não pode ser aberto dentro de outro site (clickjacking);
 *  - o navegador não "adivinha" o tipo do arquivo (MIME sniffing);
 *  - links clicados no painel não levam o endereço dele;
 *  - a página só carrega scripts e estilos do próprio sistema (CSP). As fotos das lojas vêm de fora (img https:).
 *  - respostas da API não ficam guardadas em cache (têm dados da conta).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CabecalhosSeguranca extends OncePerRequestFilter {
    private static final String CSP = String.join("; ",
            "default-src 'self'",
            "script-src 'self'",
            "style-src 'self' 'unsafe-inline'",
            "img-src 'self' data: https: http:",
            "font-src 'self' data:",
            "connect-src 'self' http://localhost:3333 http://127.0.0.1:3333",
            "frame-ancestors 'none'",
            "base-uri 'self'",
            "form-action 'self'",
            "object-src 'none'");

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("Referrer-Policy", "no-referrer");
        res.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=()");
        res.setHeader("Cross-Origin-Opener-Policy", "same-origin");
        res.setHeader("Content-Security-Policy", CSP);
        String uri = req.getRequestURI();
        if (uri.startsWith("/api/")) res.setHeader("Cache-Control", "no-store");
        chain.doFilter(req, res);
    }
}
