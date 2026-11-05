package br.ofertasdahora.config;

import br.ofertasdahora.web.AuthInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * CORS igual ao sistema em Node (só o endereço do painel) e o painel já compilado servido daqui mesmo:
 * qualquer caminho que não seja /api, /health ou /internal devolve o index.html (rotas do React).
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {
    private final AuthInterceptor auth;
    private final Path painel;

    public WebConfig(AuthInterceptor auth, @Value("${achadinho.painel}") String painel) {
        this.auth = auth;
        this.painel = DotEnv.raiz().resolve(painel).normalize();
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String web = DotEnv.get("WEB_URL", "http://127.0.0.1:8080");
        Set<String> origens = new LinkedHashSet<>();
        origens.add(web);
        origens.add(web.replace("127.0.0.1", "localhost"));
        origens.add(web.replace("localhost", "127.0.0.1"));
        // O painel também abre direto pelo endereço do Java (http://127.0.0.1:3333), sem o Vite do Node.
        String porta = DotEnv.get("PORT", "3333");
        origens.add("http://127.0.0.1:" + porta);
        origens.add("http://localhost:" + porta);
        registry.addMapping("/**").allowedOrigins(origens.toArray(String[]::new))
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS").allowedHeaders("*");
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(auth).addPathPatterns("/api/**");
    }

    @Override
    public void addViewControllers(org.springframework.web.servlet.config.annotation.ViewControllerRegistry registry) {
        registry.addViewController("/").setViewName("forward:/index.html");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        if (!Files.isDirectory(painel)) return;
        Resource raiz = new org.springframework.core.io.FileSystemResource(painel.toString() + "/");
        registry.addResourceHandler("/**").addResourceLocations(raiz)
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource getResource(String caminho, Resource local) throws IOException {
                        if (caminho.isEmpty() || caminho.endsWith("/")) return local.createRelative("index.html");
                        Resource r = local.createRelative(caminho);
                        if (r.exists() && r.isReadable() && r.getFile().isFile()) return r;
                        if (caminho.startsWith("api/") || caminho.startsWith("internal/") || caminho.equals("health")) return null;
                        return local.createRelative("index.html");
                    }
                });
    }
}
