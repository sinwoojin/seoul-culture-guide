package culture.web;

import java.io.StringReader;
import java.net.URI;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class FixtureInput {
    record Row(EventApi.Event event, List<EventApi.EventLink> links) {}
    record Page<T>(int total, int received, List<T> rows) {}
    record KopisRow(String id, String title, String genre, String venue,
                    LocalDate start, LocalDate end, String area) {}

    static Page<Row> seoul(String body) {
        JsonNode root = JsonMapper.shared().readTree(body).path("culturalEventInfo");
        if (!"INFO-000".equals(root.path("RESULT").path("CODE").asText())
            || !root.path("row").isArray() || !root.path("list_total_count").isIntegralNumber()) {
            throw new IllegalArgumentException("서울시 응답 상태 또는 형식 오류");
        }
        var rows = new ArrayList<Row>();
        for (JsonNode node : root.path("row")) {
            String district = node.path("GUNAME").asText().strip();
            if (outsideSeoul(district)) continue;
            String sourceUrl = node.path("HMPG_ADDR").asText();
            String id = seoulId(sourceUrl);
            var event = new EventApi.Event("seoul", id, required(node.path("TITLE").asText()),
                category("seoul", node.path("CODENAME").asText()), EventApi.DISTRICTS.contains(district) ? district : null,
                node.path("PLACE").asText(), date(node.path("STRTDATE").asText()),
                date(node.path("END_DATE").asText()), node.path("PRO_TIME").asText(), sourceUrl, true);
            ensurePeriod(event.startDate(), event.endDate());
            String external = node.path("ORG_LINK").asText();
            List<EventApi.EventLink> links = List.of();
            if (!external.isBlank() && !external.equals(sourceUrl)) {
                try {
                    LinkKey.parse(external, false);
                    links = List.of(new EventApi.EventLink("주최 측 안내", external));
                } catch (IllegalArgumentException ignored) { }
            }
            rows.add(new Row(event, links));
        }
        int total = root.path("list_total_count").asInt();
        int received = root.path("row").size();
        if (total < received) throw new IllegalArgumentException("서울시 총건수 불일치");
        return new Page<>(total, received, rows);
    }

    private static boolean outsideSeoul(String district) {
        return district.matches("^(경기|인천|강원|충북|충남|충청|전북|전남|전라|경북|경남|경상|제주|부산|대구|대전|세종|울산|광주)(?:도|시|광역시|특별자치시|특별자치도|북도|남도)?(?:\\s.*)?$")
            || district.equals("서울 외") || district.equals("서울 외 지역");
    }

    static List<KopisRow> kopisList(String text) {
        return nodes(text).stream().map(FixtureInput::kopisRow).toList();
    }

    static Row kopisDetail(KopisRow item, String text) {
        List<Element> nodes = nodes(text);
        if (nodes.size() != 1) throw new IllegalArgumentException("KOPIS 상세 건수 오류");
        Element detail = nodes.getFirst();
        KopisRow actual = kopisRow(detail);
        if (!item.id().equals(actual.id()) || !item.start().equals(actual.start())
            || !item.end().equals(actual.end()) || !item.area().equals(actual.area())) {
            throw new IllegalArgumentException("KOPIS 목록·상세 불일치 " + item.id());
        }
        var links = new ArrayList<EventApi.EventLink>();
        var entries = detail.getElementsByTagName("relate");
        for (int i = 0; i < entries.getLength(); i++) {
            var entry = (Element) entries.item(i);
            var url = value(entry, "relateurl");
            try {
                LinkKey.parse(url, false);
                links.add(new EventApi.EventLink(value(entry, "relatenm"), url));
            } catch (IllegalArgumentException ignored) {
                // 복구 가능한 링크 오류는 행사 저장을 막지 않는다.
            }
        }
        var event = new EventApi.Event("kopis", item.id(), item.title(), category("kopis", item.genre()),
            null, item.venue(), item.start(), item.end(), value(detail, "dtguidance"), null, true);
        return new Row(event, links);
    }

    static String category(String source, String raw) {
        Map<String, String> labels = source.equals("seoul")
            ? Map.of("전시/미술", "exhibition", "영화", "film", "콘서트", "concert", "클래식", "music",
                "국악", "music", "연극", "theatre", "뮤지컬/오페라", "musical", "무용", "dance")
            : Map.of("대중음악", "concert", "서양음악(클래식)", "music", "한국음악(국악)", "music",
                "연극", "theatre", "뮤지컬", "musical", "무용(서양/한국무용)", "dance");
        return raw == null ? "other" : labels.getOrDefault(raw.strip(), "other");
    }

    private static String seoulId(String value) {
        URI uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !"culture.seoul.go.kr".equalsIgnoreCase(uri.getHost())
            || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)
            || !"/culture/culture/cultureEvent/view.do".equals(uri.getRawPath()) || uri.getRawQuery() == null) {
            throw new IllegalArgumentException("서울시 행사 주소 오류");
        }
        var ids = new ArrayList<String>();
        for (String query : uri.getRawQuery().split("&")) {
            var pair = query.split("=", 2);
            if (java.net.URLDecoder.decode(pair[0], java.nio.charset.StandardCharsets.UTF_8).equals("cultcode")) {
                ids.add(pair.length == 2 ? java.net.URLDecoder.decode(pair[1],
                    java.nio.charset.StandardCharsets.UTF_8) : "");
            }
        }
        if (ids.size() != 1 || !ids.getFirst().matches("[0-9]{1,32}")) throw new IllegalArgumentException("서울시 ID 오류");
        return ids.getFirst();
    }

    private static List<Element> nodes(String text) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            var root = factory.newDocumentBuilder().parse(new InputSource(new StringReader(text))).getDocumentElement();
            if (!root.getTagName().equals("dbs")) throw new IllegalArgumentException();
            var result = new ArrayList<Element>();
            for (var child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child instanceof Element element) {
                    if (!element.getTagName().equals("db")) throw new IllegalArgumentException();
                    result.add(element);
                }
            }
            return result;
        } catch (Exception malformed) {
            throw new IllegalArgumentException("KOPIS XML 응답 형식 오류");
        }
    }

    private static KopisRow kopisRow(Element element) {
        String id = value(element, "mt20id");
        if (!id.matches("PF[0-9]+")) throw new IllegalArgumentException("KOPIS ID 오류");
        LocalDate start = date(value(element, "prfpdfrom"));
        LocalDate end = date(value(element, "prfpdto"));
        ensurePeriod(start, end);
        return new KopisRow(id, required(value(element, "prfnm")), value(element, "genrenm"),
            value(element, "fcltynm"), start, end, value(element, "area"));
    }

    private static String value(Element root, String name) {
        var elements = root.getElementsByTagName(name);
        return elements.getLength() == 0 ? "" : elements.item(0).getTextContent().strip();
    }

    private static String required(String input) {
        if (input.isBlank()) throw new IllegalArgumentException("행사 제목 누락");
        return input.strip();
    }

    private static LocalDate date(String input) {
        String text = input.strip().replace('.', '-');
        if (text.length() == 10) return LocalDate.parse(text);
        return java.time.LocalDateTime.parse(input.replace(' ', 'T')).toLocalDate();
    }

    private static void ensurePeriod(LocalDate start, LocalDate end) {
        if (start.isAfter(end)) throw new IllegalArgumentException("행사 기간 역전");
    }
}
