package culture.web;

import java.net.URI;
import java.net.IDN;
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
            || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("유효한 HTTPS 링크를 입력해 주세요.");
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        int port = uri.getPort();
        if (host == null) {
            // URI accepts a Unicode registry authority but getHost() returns null.
            // Normalize only a genuine Unicode host, not ambiguous encoded authorities.
            String authority = uri.getRawAuthority();
            if (authority == null || authority.contains("@") || authority.contains("%")
                || authority.codePoints().allMatch(code -> code < 128)) throw new IllegalArgumentException("유효한 HTTPS 링크를 입력해 주세요.");
            int colon = authority.lastIndexOf(':');
            if (colon >= 0) {
                String suffix = authority.substring(colon + 1);
                if (!suffix.matches("[0-9]{1,5}")) throw new IllegalArgumentException("링크 포트 오류");
                port = Integer.parseInt(suffix);
                authority = authority.substring(0, colon);
            }
            host = IDN.toASCII(authority, IDN.USE_STD3_ASCII_RULES);
            if (host.isBlank() || host.length() > 253) throw new IllegalArgumentException("링크 호스트 오류");
        }
        if (port > 65535) throw new IllegalArgumentException("링크 포트 오류");
        host = host.toLowerCase(Locale.ROOT);
        String path = uri.getRawPath();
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
