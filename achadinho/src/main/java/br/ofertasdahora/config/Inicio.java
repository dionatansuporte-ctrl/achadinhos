package br.ofertasdahora.config;

import br.ofertasdahora.lojas.MlCategorias;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** O que roda quando o sistema sobe. */
@Component
public class Inicio {
    private final MlCategorias categorias;

    public Inicio(MlCategorias categorias) { this.categorias = categorias; }

    @EventListener(ApplicationReadyEvent.class)
    public void pronto() {
        categorias.aquece();
    }
}
