package edu.mcw.rgd;

import edu.mcw.rgd.datamodel.Strain;
import edu.mcw.rgd.datamodel.XdbId;
import edu.mcw.rgd.process.MemoryMonitor;
import edu.mcw.rgd.process.Utils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.core.io.FileSystemResource;

import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author mtutaj
 * <p>
 * Maintains NBRP (National BioResource Project for the Rat in Japan) cross-references in
 * RGD_ACC_XDB for rat strains.
 * <p>
 * The NBRP strain list is the incoming source; each RGD rat strain is connected to it through
 * the NBRP StrainID already stored in the strain's SOURCE / ORIGINATION link
 * (.../Strains_d.aspx?StrainID=N), with the strain symbol used as additional verification.
 * For every match an RGD_ACC_XDB row is maintained with ACC_ID = StrainID (stable internal id)
 * and LINK_TEXT = NBRP Rat No (the value shown to users).
 */
public class NbrpImport {

    private NbrpDAO dao = new NbrpDAO();
    private String version;
    private int xdbKey;
    private String srcPipeline;
    private String strainsListUrl;

    Logger log = LogManager.getLogger("status");

    // matches the NBRP StrainID inside a SOURCE / ORIGINATION link, tolerant of http/https,
    // /NBR/ vs /nbr/ and trailing spaces:  ...Strains_d.aspx?StrainID=14 >
    static final Pattern STRAIN_ID = Pattern.compile("Strains_d\\.aspx\\?StrainID=(\\d+)", Pattern.CASE_INSENSITIVE);

    public static void main(String[] args) throws Exception {

        long time0 = System.currentTimeMillis();
        Logger log = LogManager.getLogger("status");

        try {
            DefaultListableBeanFactory bf = new DefaultListableBeanFactory();
            new XmlBeanDefinitionReader(bf).loadBeanDefinitions(new FileSystemResource("properties/AppConfigure.xml"));
            NbrpImport manager = (NbrpImport) (bf.getBean("manager"));
            manager.run();
            log.info("=== OK === elapsed time: " + Utils.formatElapsedTime(time0, System.currentTimeMillis()));
        } catch (Exception e) {
            Utils.printStackTrace(e, log);
            log.info("=== FAILED === elapsed time: " + Utils.formatElapsedTime(time0, System.currentTimeMillis()));
            throw e;
        }
    }

    public void run() throws Exception {

        MemoryMonitor memoryMonitor = new MemoryMonitor();
        memoryMonitor.start();

        try {
            log.info(""); // blank line separates runs in the appended status log
            log.info(getVersion());
            log.info("   " + dao.getConnectionInfo());
            SimpleDateFormat sdt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            log.info("   started at " + sdt.format(new Date()));

            // existing NBRP cross-references in RGD
            List<XdbId> inRgd = dao.getNbrpXdbIds(getXdbKey(), getSrcPipeline());
            int initialCount = inRgd.size();
            log.info("   NBRP xdb ids in RGD: " + Utils.formatThousands(initialCount));

            // incoming = NBRP strain list joined to RGD strains via the StrainID link
            List<XdbId> incoming = getIncomingXdbIds();
            log.info("   incoming NBRP xdb ids: " + Utils.formatThousands(incoming.size()));

            // three-way comparison (identity = XDB_KEY + RGD_ID + ACC_ID + SRC_PIPELINE)
            Map<XdbId, XdbId> inRgdByKey = new HashMap<>();
            for (XdbId x : inRgd) {
                inRgdByKey.put(x, x);
            }
            Map<XdbId, XdbId> incomingByKey = new LinkedHashMap<>();
            for (XdbId x : incoming) {
                incomingByKey.putIfAbsent(x, x);
            }

            Collection<XdbId> toInsert = new ArrayList<>();
            Collection<XdbId> matching = new ArrayList<>();   // identical -> refresh modification date
            Collection<XdbId> ratNoChanged = new ArrayList<>(); // same key, different Rat No -> update link text

            for (XdbId inc : incomingByKey.values()) {
                XdbId ex = inRgdByKey.get(inc);
                if (ex == null) {
                    toInsert.add(inc);
                } else if (!Utils.stringsAreEqual(ex.getLinkText(), inc.getLinkText())) {
                    ex.setLinkText(inc.getLinkText());
                    ratNoChanged.add(ex);
                } else {
                    matching.add(ex);
                }
            }
            Collection<XdbId> toDelete = new ArrayList<>();
            for (XdbId ex : inRgd) {
                if (!incomingByKey.containsKey(ex)) {
                    toDelete.add(ex);
                }
            }

            int diff = 0;
            if (!toInsert.isEmpty()) {
                log.info("  NBRP xdb ids inserted: " + Utils.formatThousands(toInsert.size()));
                dao.insertXdbs(toInsert);
                diff += toInsert.size();
            }
            if (!toDelete.isEmpty()) {
                log.info("  NBRP xdb ids deleted: " + Utils.formatThousands(toDelete.size()));
                dao.deleteXdbIds(toDelete);
                diff -= toDelete.size();
            }
            if (!ratNoChanged.isEmpty()) {
                log.info("  NBRP xdb ids with Rat No changed: " + Utils.formatThousands(ratNoChanged.size()));
                for (XdbId x : ratNoChanged) {
                    dao.updateLinkText(x.getKey(), x.getLinkText());
                }
            }
            if (!matching.isEmpty()) {
                log.info("  NBRP xdb ids matching: " + Utils.formatThousands(matching.size()));
                dao.updateModificationDate(matching);
            }

            log.info("final NBRP xdb id count: " + Utils.formatThousands(initialCount + diff)
                    + (diff != 0 ? "   (" + (diff > 0 ? "+" : "") + diff + ")" : "   no change"));
        } finally {
            memoryMonitor.stop();
            log.info(memoryMonitor.getSummary());
        }
    }

    /**
     * Build the incoming cross-references: download the NBRP strain list, then for every active
     * RGD rat strain that carries an NBRP StrainID link, look up its Rat No on the list and emit
     * an XdbId (ACC_ID = StrainID, LINK_TEXT = Rat No). The strain symbol is verified against the
     * NBRP strain name; mismatches are logged but still loaded (the StrainID link is authoritative).
     */
    List<XdbId> getIncomingXdbIds() throws Exception {

        Map<Integer, NbrpStrainListParser.NbrpStrain> nbrpByStrainId =
                new NbrpStrainListParser(getStrainsListUrl()).downloadAll();

        List<Strain> strains = dao.getActiveStrains();

        int withLink = 0, notOnList = 0, symbolMismatch = 0, mismatchShown = 0;
        List<XdbId> incoming = new ArrayList<>();

        for (Strain s : strains) {
            Integer strainId = parseStrainId(s);
            if (strainId == null) {
                continue;
            }
            withLink++;

            NbrpStrainListParser.NbrpStrain nbrp = nbrpByStrainId.get(strainId);
            if (nbrp == null) {
                notOnList++;
                log.debug("  RGD:" + s.getRgdId() + " (" + s.getSymbol() + ") links StrainID=" + strainId
                        + " but it is not on the NBRP list (or has no Rat No)");
                continue;
            }

            // additional verification: strain symbol vs NBRP strain name
            if (!symbolsMatch(s.getSymbol(), nbrp.name)) {
                symbolMismatch++;
                if (mismatchShown++ < 20) {
                    log.warn("  SYMBOL MISMATCH RGD:" + s.getRgdId() + " StrainID=" + strainId
                            + "  RGD[" + s.getSymbol() + "]  NBRP[" + nbrp.name + "]  (loaded anyway)");
                }
            }

            XdbId x = new XdbId();
            x.setRgdId(s.getRgdId());
            x.setXdbKey(getXdbKey());
            x.setSrcPipeline(getSrcPipeline());
            x.setAccId(String.valueOf(strainId));
            x.setLinkText(nbrp.ratNo);
            x.setCreationDate(new Date());
            x.setModificationDate(new Date());
            incoming.add(x);
        }

        log.info("   RGD rat strains with NBRP StrainID link: " + Utils.formatThousands(withLink));
        if (notOnList != 0) {
            log.info("   ...StrainID not found on NBRP list: " + Utils.formatThousands(notOnList));
        }
        if (symbolMismatch != 0) {
            log.info("   ...symbol mismatches (loaded, see warnings): " + Utils.formatThousands(symbolMismatch));
        }
        return incoming;
    }

    /** first NBRP StrainID found in the strain's SOURCE then ORIGINATION link, or null */
    Integer parseStrainId(Strain s) {
        Integer id = firstStrainId(s.getSource());
        if (id == null) {
            id = firstStrainId(s.getOrigination());
        }
        return id;
    }

    static Integer firstStrainId(String text) {
        if (text == null) {
            return null;
        }
        Matcher m = STRAIN_ID.matcher(text);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    /** loose comparison: strip html tags / whitespace, case-insensitive */
    static boolean symbolsMatch(String rgdSymbol, String nbrpName) {
        return normalize(rgdSymbol).equals(normalize(nbrpName));
    }

    static String normalize(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("<[^>]+>", "").replaceAll("\\s+", "").toLowerCase();
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public int getXdbKey() {
        return xdbKey;
    }

    public void setXdbKey(int xdbKey) {
        this.xdbKey = xdbKey;
    }

    public String getSrcPipeline() {
        return srcPipeline;
    }

    public void setSrcPipeline(String srcPipeline) {
        this.srcPipeline = srcPipeline;
    }

    public String getStrainsListUrl() {
        return strainsListUrl;
    }

    public void setStrainsListUrl(String strainsListUrl) {
        this.strainsListUrl = strainsListUrl;
    }
}
