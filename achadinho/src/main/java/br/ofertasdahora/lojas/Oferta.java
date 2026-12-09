package br.ofertasdahora.lojas;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** Oferta encontrada numa loja (o "ShopeeOffer" do sistema em Node): o formato comum das três lojas. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Oferta {
    public String itemId;
    public String title;
    public String imageUrl;
    public Double price;
    public Double oldPrice;
    public Integer discountPercent;
    public Double commissionRate;   // em %, ex.: 12.5
    public Double commissionValue;  // R$ estimado por venda
    public Double sales;
    public Double rating;
    public String shopName;
    public String productUrl;
    public String affiliateUrl;
    public String marketplace;      // SHOPEE | MERCADO_LIVRE | AMAZON
    public List<Integer> categoryIds; // Shopee: categoria de nível 1, 2 e 3
    /** Veio da vitrine do portal de afiliados do Mercado Livre (não de uma busca pelo termo): passa pelo filtro estrito de termo. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean vitrine;

    public Oferta copia() {
        Oferta o = new Oferta();
        o.vitrine = vitrine;
        o.itemId = itemId; o.title = title; o.imageUrl = imageUrl; o.price = price; o.oldPrice = oldPrice;
        o.discountPercent = discountPercent; o.commissionRate = commissionRate; o.commissionValue = commissionValue;
        o.sales = sales; o.rating = rating; o.shopName = shopName; o.productUrl = productUrl; o.affiliateUrl = affiliateUrl;
        o.marketplace = marketplace; o.categoryIds = categoryIds;
        return o;
    }

    /** Desconto informado ou calculado pelo "de/por". */
    public int desconto() {
        if (discountPercent != null && discountPercent > 0) return discountPercent;
        if (oldPrice != null && price != null && oldPrice > price) return (int) Math.round((1 - price / oldPrice) * 100);
        return 0;
    }
}
