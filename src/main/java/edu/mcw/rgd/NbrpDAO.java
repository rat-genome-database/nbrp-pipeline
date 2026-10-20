package edu.mcw.rgd;

import edu.mcw.rgd.dao.impl.StrainDAO;
import edu.mcw.rgd.dao.impl.XdbIdDAO;
import edu.mcw.rgd.datamodel.Strain;
import edu.mcw.rgd.datamodel.XdbId;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * @author mtutaj
 * wrapper to handle all DAO code
 */
public class NbrpDAO {

    private final XdbIdDAO xdao = new XdbIdDAO();
    private final StrainDAO sdao = new StrainDAO();

    Logger logInserted = LogManager.getLogger("inserted");
    Logger logDeleted = LogManager.getLogger("deleted");

    public String getConnectionInfo() {
        return xdao.getConnectionInfo();
    }

    /** existing NBRP cross-references in RGD (XDB_KEY + SRC_PIPELINE) */
    public List<XdbId> getNbrpXdbIds(int xdbKey, String srcPipeline) throws Exception {
        XdbId filter = new XdbId();
        filter.setXdbKey(xdbKey);
        filter.setSrcPipeline(srcPipeline);
        return xdao.getXdbIds(filter);
    }

    /** all active strains (rat) */
    public List<Strain> getActiveStrains() throws Exception {
        return sdao.getActiveStrains();
    }

    /**
     * insert a bunch of XdbIds; duplicate entries are not inserted
     * (same RGD_ID, XDB_KEY, ACC_ID, SRC_PIPELINE)
     */
    public int insertXdbs(Collection<XdbId> xdbs) throws Exception {
        for (XdbId xdbId : xdbs) {
            logInserted.debug(xdbId.dump("|"));
        }
        return xdao.insertXdbs(new ArrayList<>(xdbs));
    }

    /** delete a list of RGD_ACC_XDB rows */
    public int deleteXdbIds(Collection<XdbId> xdbIds) throws Exception {
        for (XdbId xdbId : xdbIds) {
            logDeleted.debug(xdbId.dump("|"));
        }
        return xdao.deleteXdbIds(new ArrayList<>(xdbIds));
    }

    /** refresh MODIFICATION_DATE for matching rows (audit trail) */
    public int updateModificationDate(Collection<XdbId> xdbIds) throws Exception {
        List<Integer> accXdbKeys = new ArrayList<>(xdbIds.size());
        for (XdbId xdbId : xdbIds) {
            accXdbKeys.add(xdbId.getKey());
        }
        return xdao.updateModificationDate(accXdbKeys);
    }

    /** update LINK_TEXT (NBRP Rat No) for an existing row, preserving its creation date */
    public int updateLinkText(int accXdbKey, String linkText) throws Exception {
        return xdao.update("UPDATE rgd_acc_xdb SET link_text=?, modification_date=LOCALTIMESTAMP(0) WHERE acc_xdb_key=?",
                linkText, accXdbKey);
    }
}
