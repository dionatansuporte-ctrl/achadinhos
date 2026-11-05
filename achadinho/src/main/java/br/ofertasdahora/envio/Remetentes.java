package br.ofertasdahora.envio;

import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Registro dos remetentes por tipo de canal. */
@Service
public class Remetentes {
    private final Map<String, Remetente> porTipo = new HashMap<>();

    public Remetentes(List<Remetente> remetentes) {
        for (Remetente r : remetentes) porTipo.put(r.tipo(), r);
    }

    public Remetente para(String tipo) { return porTipo.get(tipo); }

    public static String nomeDoServico(String tipo) {
        return "TELEGRAM".equals(tipo) ? "Telegram" : "INSTAGRAM".equals(tipo) ? "Instagram" : "WhatsApp";
    }
}
