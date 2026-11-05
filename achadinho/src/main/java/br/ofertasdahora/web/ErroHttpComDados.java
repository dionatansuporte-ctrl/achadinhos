package br.ofertasdahora.web;

import java.util.Map;

/** Erro HTTP cujo corpo leva mais campos além de "error" (ex.: usedBy). */
public class ErroHttpComDados extends ErroHttp {
    public final Map<String, Object> dados;

    public ErroHttpComDados(int status, Map<String, Object> dados) {
        super(status, String.valueOf(dados.getOrDefault("error", "Erro.")));
        this.dados = dados;
    }
}
