package edu.mcw.rgd;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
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
 * http://www.anim.med.kyoto-u.ac.jp/nbr/strains/Strains_list.aspx
 * <p>
 * The page is an ASP.NET WebForms GridView paginated via __doPostBack. This parser walks the
 * pages (at the largest available page size) carrying __VIEWSTATE / __EVENTVALIDATION and the
 * session cookie forward, and extracts one record per strain row:
 * <ul>
 *   <li>NBRP Rat No   (1st cell; may be blank -- such rows are skipped)</li>
 *   <li>StrainID      (from the strain-name link 'Strains_d.aspx?StrainID=N')</li>
 *   <li>strain name   (link text, html tags stripped -- used for symbol verification)</li>
 * </ul>
 *
 * @author mtutaj
 */
public class NbrpStrainListParser {

    static final int PAGE_SIZE = 400; // largest size offered by the StrainsPageSize selector
    static final int MAX_PAGES = 200; // safety cap

    private final String listUrl;
    private final HttpClient client;

    Logger log = LogManager.getLogger("status");

    public NbrpStrainListParser(String listUrl) {
        this.listUrl = listUrl;
        this.client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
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

        // initial GET establishes the session cookie and the first set of hidden fields
        String html = httpGet(listUrl);

        // switch to the largest page size (a postback through the navigator control)
        String navTarget = findNavigatorTarget(html);
        html = httpPostBack(html, navTarget, "navigate");

        int page = 1;
        int blankRatNo = 0;
        while (page <= MAX_PAGES) {
            int before = byStrainId.size();
            blankRatNo += parseRows(html, byStrainId);

            int maxPage = detectMaxPage(html);
            log.debug("  NBRP list page " + page + "/" + maxPage + " -- strains so far: " + byStrainId.size());

            if (page >= maxPage) {
                break;
            }
            page++;
            navTarget = findNavigatorTarget(html);
            html = httpPostBack(html, navTarget, String.valueOf(page));

            // guard against a page that yields no new rows (avoids an infinite loop)
            if (byStrainId.size() == before && page > maxPage) {
                break;
            }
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

    /** the __doPostBack target of a navigator/pager control, e.g. 'Strains$ctl26$Navigator' */
    String findNavigatorTarget(String html) throws Exception {
        Matcher m = Pattern.compile("__doPostBack\\('([^']*Navigator)'", Pattern.CASE_INSENSITIVE).matcher(html);
        if (m.find()) {
            return m.group(1);
        }
        throw new Exception("could not locate the NBRP list pager (Navigator) control on the page");
    }

    /** highest page number referenced by the navigator's __doPostBack links on the current page */
    int detectMaxPage(String html) {
        int max = 1;
        Matcher m = Pattern.compile("__doPostBack\\('[^']*Navigator','(\\d+)'\\)").matcher(html);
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

    /** emulate __doPostBack(target, argument), carrying the hidden fields from the supplied page */
    String httpPostBack(String prevHtml, String target, String argument) throws Exception {

        Map<String, String> form = new LinkedHashMap<>();
        form.put("__EVENTTARGET", target);
        form.put("__EVENTARGUMENT", argument);
        form.put("__VIEWSTATE", hidden(prevHtml, "__VIEWSTATE"));
        form.put("__VIEWSTATEGENERATOR", hidden(prevHtml, "__VIEWSTATEGENERATOR"));
        form.put("__EVENTVALIDATION", hidden(prevHtml, "__EVENTVALIDATION"));
        form.put("StrainsPageSize", String.valueOf(PAGE_SIZE));

        HttpRequest req = HttpRequest.newBuilder(URI.create(listUrl))
                .timeout(Duration.ofSeconds(120))
                .header("User-Agent", "RGD-nbrp-pipeline")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(urlEncode(form)))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new Exception("POST " + listUrl + " (" + target + "," + argument + ") returned HTTP " + resp.statusCode());
        }
        return resp.body();
    }

    /** value of an ASP.NET hidden input (id="NAME" value="..."), order-independent */
    static String hidden(String html, String name) {
        Matcher m = Pattern.compile("id=\"" + Pattern.quote(name) + "\"[^>]*\\bvalue=\"([^\"]*)\"", Pattern.DOTALL).matcher(html);
        if (m.find()) {
            return m.group(1);
        }
        // value may precede id in markup
        m = Pattern.compile("name=\"" + Pattern.quote(name) + "\"[^>]*\\bvalue=\"([^\"]*)\"", Pattern.DOTALL).matcher(html);
        return m.find() ? m.group(1) : "";
    }

    static String urlEncode(Map<String, String> form) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
              .append('=')
              .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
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
        String url = args.length > 0 ? args[0] : "http://www.anim.med.kyoto-u.ac.jp/nbr/strains/Strains_list.aspx";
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
