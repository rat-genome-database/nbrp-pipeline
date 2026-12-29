package edu.mcw.rgd;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Downloads and parses the NBRP Rat strain list at
 * https://www.anim.med.kyoto-u.ac.jp/nbr/strains/Strains_list.aspx
 * <p>
 * The list is paginated with plain links (?StrainsPage=N&amp;StrainsPageSize=M). This parser
 * GETs every page at the largest available page size and extracts one record per strain row:
 * <ul>
 *   <li>NBRP Rat No   (1st cell; may be blank -- such rows are skipped)</li>
 *   <li>StrainID      (from the strain-name link 'Strains_d.aspx?StrainID=N')</li>
 *   <li>strain name   (link text, html tags stripped -- used for symbol verification)</li>
 * </ul>
 *
 * @author mtutaj
 */
public class NbrpStrainListParser {

    static final int PAGE_SIZE = 400; // largest size offered by the 'Strains per page' selector
    static final int MAX_PAGES = 200; // safety cap

    private final String listUrl;
    private final HttpClient client;

    Logger log = LogManager.getLogger("status");

    public NbrpStrainListParser(String listUrl) {
        this.listUrl = listUrl;
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(60))
                .build();
    }

    public static class NbrpStrain {
        public final int strainId;
        public final String ratNo;
        public final String name;

        public NbrpStrain(int strainId, String ratNo, String name) {
            this.strainId = strainId;
            this.ratNo = ratNo;
            this.name = name;
        }
    }

    /** download every strain row from the NBRP list, keyed by StrainID */
    public Map<Integer, NbrpStrain> downloadAll() throws Exception {

        Map<Integer, NbrpStrain> byStrainId = new LinkedHashMap<>();

        int blankRatNo = 0;
        for (int page = 1; page <= MAX_PAGES; page++) {
            String html = httpGet(pageUrl(page));
            blankRatNo += parseRows(html, byStrainId);

            int maxPage = detectMaxPage(html);
            log.debug("  NBRP list page " + page + "/" + maxPage + " -- strains so far: " + byStrainId.size());

            if (page >= maxPage) {
                break;
            }
        }

        // an empty list would make the loader delete every NBRP xdb id in RGD
        if (byStrainId.isEmpty()) {
            throw new Exception("no strains parsed from the NBRP list " + listUrl + " -- has the page layout changed?");
        }

        log.info("  NBRP strains parsed: " + byStrainId.size() + (blankRatNo > 0 ? " (skipped " + blankRatNo + " rows with no Rat No)" : ""));
        return byStrainId;
    }

    /** parse all data rows on a page; returns the count of rows skipped for having no Rat No */
    int parseRows(String html, Map<Integer, NbrpStrain> out) {
        int skipped = 0;
        Matcher rowM = Pattern.compile("<tr[^>]*>(.*?)</tr>", Pattern.DOTALL).matcher(html);
        while (rowM.find()) {
            String row = rowM.group(1);
            Matcher idM = Pattern.compile("Strains_d\\.aspx\\?StrainID=(\\d+)", Pattern.CASE_INSENSITIVE).matcher(row);
            if (!idM.find()) {
                continue; // not a data row
            }
            int strainId = Integer.parseInt(idM.group(1));

            List<String> cells = new ArrayList<>();
            Matcher cM = Pattern.compile("<td[^>]*>(.*?)</td>", Pattern.DOTALL).matcher(row);
            while (cM.find()) {
                cells.add(cM.group(1));
            }
            if (cells.isEmpty()) {
                continue;
            }
            String ratNo = stripTags(cells.get(0));
            String name = cells.size() > 1 ? stripTags(cells.get(1)) : "";

            if (ratNo.isEmpty()) {
                skipped++;
                continue; // no Rat No -> nothing to use as link text
            }
            out.putIfAbsent(strainId, new NbrpStrain(strainId, ratNo, name));
        }
        return skipped;
    }

    /** url of the given page of the list, at the largest page size */
    String pageUrl(int page) {
        return listUrl + (listUrl.contains("?") ? "&" : "?") + "StrainsPage=" + page + "&StrainsPageSize=" + PAGE_SIZE;
    }

    /** highest page number referenced by the pager links (?StrainsPage=N) on the current page */
    int detectMaxPage(String html) {
        int max = 1;
        Matcher m = Pattern.compile("[?&;]StrainsPage=(\\d+)").matcher(html);
        while (m.find()) {
            max = Math.max(max, Integer.parseInt(m.group(1)));
        }
        return max;
    }

    String httpGet(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(120))
                .header("User-Agent", "RGD-nbrp-pipeline")
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new Exception("GET " + url + " returned HTTP " + resp.statusCode());
        }
        return resp.body();
    }

    /** strip html tags, decode the few entities that occur in these cells, collapse whitespace */
    static String stripTags(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("<[^>]+>", "");
        t = t.replace("&nbsp;", " ")
             .replace("&amp;", "&")
             .replace("&lt;", "<")
             .replace("&gt;", ">")
             .replace("&quot;", "\"");
        return t.replaceAll("\\s+", " ").trim();
    }

    /** standalone harness: prints how many strains were parsed (no DB writes) */
    public static void main(String[] args) throws Exception {
        String url = args.length > 0 ? args[0] : "https://www.anim.med.kyoto-u.ac.jp/nbr/strains/Strains_list.aspx";
        Map<Integer, NbrpStrain> strains = new NbrpStrainListParser(url).downloadAll();
        System.out.println("parsed " + strains.size() + " strains");
        int shown = 0;
        for (NbrpStrain s : strains.values()) {
            System.out.println("  StrainID=" + s.strainId + "  RatNo=" + s.ratNo + "  name=" + s.name);
            if (++shown >= 15) {
                break;
            }
        }
    }
}
