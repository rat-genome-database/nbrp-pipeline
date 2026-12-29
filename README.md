# nbrp-pipeline

Maintains **NBRP** (National BioResource Project for the Rat in Japan) cross-references in
`RGD_ACC_XDB` for rat strains, replacing the ad-hoc storage of NBRP Rat Numbers as strain aliases.

## How It Works

The [NBRP rat strain list](https://www.anim.med.kyoto-u.ac.jp/nbr/strains/Strains_list.aspx) is the
incoming source. Each NBRP strain is connected to its RGD strain through the NBRP **StrainID** that
RGD already stores in the strain's `SOURCE` / `ORIGINATION` link, e.g.:

```
<a href=http://www.anim.med.kyoto-u.ac.jp/NBR/strains/Strains_d.aspx?StrainID=14 > ... </a>
```

Each run performs three steps (incremental, cosmic-pipeline style):

1. **Retrieve** — downloads the full NBRP strain list (StrainID, Rat No, name) and all existing
   NBRP cross-references in RGD (`XDB_KEY=168`, `SRC_PIPELINE=NBRP`).
2. **Compare** — for every active RGD rat strain that carries an NBRP `StrainID` link, looks up the
   Rat No on the list and builds the incoming cross-reference. The RGD strain **symbol** is verified
   against the NBRP strain name (mismatches are logged but still loaded — the curator-maintained
   StrainID link is authoritative). A three-way set comparison determines inserts / deletes /
   matches; Rat No changes on an existing row update its `LINK_TEXT`.
3. **Sync** — inserts new references, deletes obsolete ones, refreshes modification dates on
   matching rows, and updates `LINK_TEXT` where the Rat No changed.

## Output

For every matched strain an `RGD_ACC_XDB` row is maintained with:

- `XDB_KEY` = 168 (NBRP)
- `SRC_PIPELINE` = `NBRP`
- `ACC_ID` = the NBRP **StrainID** (stable internal id; appended to `RGD_XDB.XDB_URL` to form the link)
- `LINK_TEXT` = the NBRP **Rat No** (the value shown to users)
- `RGD_ID` = the strain's RGD ID

The `RGD_XDB` definition row (one-time):

```sql
INSERT INTO rgd_xdb (xdb_key, xdb_name, xdb_url)
VALUES (168, 'NBRP', 'https://www.anim.med.kyoto-u.ac.jp/NBR/strains/Strains_d.aspx?StrainID=');
```

## Build and run

Requires Java 17. Built with Gradle:

```
./gradlew clean createDistro
```

Run (loads/refreshes all NBRP cross-references):

```
./run.sh
```

To validate the website scrape without touching the database:

```
java -cp 'lib/*' edu.mcw.rgd.NbrpStrainListParser
```
