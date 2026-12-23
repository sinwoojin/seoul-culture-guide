package culture.web;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;

final class LinkKey {
    static String parse(String input, boolean userInput) {
        if (input == null || input.length() > 2048) throw new IllegalArgumentException("링크를 확인해 주세요.");
        URI uri = URI.create(input.strip());
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("https") || (!userInput && scheme.equalsIgnoreCase("http")))
            || uri.getHost() == null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("유효한 HTTPS 링크를 입력해 주세요.");
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getRawPath();
        int port = uri.getPort();
        boolean defaultPort = port == -1 || port == (scheme.equals("https") ? 443 : 80);
        String query = uri.getRawQuery();
        if (defaultPort && host.equals("nol.yanolja.com") && path.startsWith("/ticket/products/")) {
            String id = path.substring("/ticket/products/".length()).replaceFirst("/$", "");
            return nol(id);
        }
        if (defaultPort && host.equals("ticket.interpark.com") && path.equalsIgnoreCase("/Ticket/Goods/GoodsInfo.asp")) {
            var values = new ArrayList<String>();
            if (query != null) {
                for (String entry : query.split("&")) {
                    String[] pair = entry.split("=", 2);
                    if (URLDecoder.decode(pair[0], StandardCharsets.UTF_8).equalsIgnoreCase("GoodsCode")) {
                        values.add(pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "");
                    }
                }
            }
            if (values.size() != 1) throw new IllegalArgumentException("상품 번호를 확인해 주세요.");
            return nol(values.getFirst());
        }
        return scheme + "://" + host + (defaultPort ? "" : ":" + port) + path + (query == null ? "" : "?" + query);
    }

    private static String nol(String id) {
        if (!id.matches("[A-Za-z0-9]{1,32}")) throw new IllegalArgumentException("상품 번호를 확인해 주세요.");
        return "nol:" + id.toUpperCase(Locale.ROOT);
    }
}
