use super::*;
use crate::sources::{Feature, Version};
use serde_json::Value;

#[cfg(test)]
mod tests;

impl Catalog {
    pub fn index_details(
        &self,
        id: &str,
        key: &str,
        feature: &Feature,
        versions: &[Version],
    ) -> Result<()> {
        let db = database(self.database_path())?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        if !entries.iter().any(|entry| entry.id == id) {
            return Err("missing".into());
        }
        let mut metadata = serde_json::json!({"credits":feature.credits,"countries":feature.countries,"premiered":feature.premiered,"minutes":feature.minutes,"rating":feature.rating,"genres":feature.genres});
        if let Some(fields) = metadata.as_object_mut() {
            fields.retain(|_, value| {
                !value.is_null() && !value.as_array().is_some_and(Vec::is_empty)
            });
        }
        let tracks=versions.iter().map(|version|serde_json::json!({"id":version.id,"height":version.height,"width":version.width,"codec":version.codec,"info":{"range":version.info.as_ref().and_then(|info|info.range.as_ref())}})).collect::<Vec<_>>();
        db.execute(
            "INSERT OR REPLACE INTO pick_details VALUES(?1,?2,?3,?4)",
            params![
                id,
                key,
                metadata.to_string(),
                Value::Array(tracks).to_string()
            ],
        )
        .map_err(|_| "storage")?;
        Ok(())
    }

    pub fn picks(&self, filter: Value, offset: u32, overlay: Vec<Value>) -> Result<Vec<Value>> {
        let updates = Value::Array(overlay).to_string();
        if updates.len() > 4 * 1024 * 1024 {
            return Err("tooLarge".into());
        }
        run(&database(self.database_path())?, &filter, offset, &updates)
    }
}

#[cfg(test)]
fn query(db: &Connection, filter: &Value, offset: u32) -> Result<Vec<Value>> {
    run(db, filter, offset, "[]")
}

fn run(db: &Connection, filter: &Value, offset: u32, updates: &str) -> Result<Vec<Value>> {
    let mut normalized = filter.clone();
    if let Some(fields) = normalized.as_object_mut() {
        fields.retain(|_, value| value != "" && !value.is_null());
    }
    let rules = normalized.to_string();
    if rules.len() > 4096 || !filter.is_object() {
        return Err("invalid".into());
    }
    let sql = r#"
    WITH known AS (
      SELECT d.source,d.media,d.parent,
        CASE WHEN extras.feature IS NULL THEN d.item ELSE json_patch(d.item,json_object('feature',json(extras.feature))) END item,
        extras.versions versions
      FROM discovered d LEFT JOIN pick_details extras USING(source,media)
      WHERE coalesce(?1->>'$.source','') IN ('',d.source) AND NOT json_extract(d.item,'$.folder')
        AND NOT EXISTS (SELECT 1 FROM videos WHERE source=d.source AND path=d.media)
      GROUP BY d.source,d.media
    ), raw AS (
      SELECT source,path media,coalesce(title,metadata->>'$.title') series,
        metadata->>'$.season' season,metadata->>'$.episode' episode,
        json_set(metadata->'$.item','$.name',coalesce(title,metadata->>'$.item.name'),'$.key',path) item,
        coalesce(year,metadata->>'$.year') yr,NULL versions FROM effective_videos
      UNION ALL
      SELECT source,media,item->>'$.feature.seriesName',item->>'$.feature.seasonNumber',
        CASE WHEN item->>'$.detail' GLOB '#[0-9]*' THEN cast(substr(item->>'$.detail',2) AS integer) END,
        item,cast(substr(coalesce(item->>'$.feature.premiered',item->>'$.detail'),1,4) AS integer),versions
      FROM known
    ), progress AS (
      SELECT source,media,title,coalesce(title->>'$.updatedAt',0) stamp,seq FROM shelf WHERE pinned=0
      UNION ALL
      SELECT value->>'$.id',value->>'$.key',value,coalesce(value->>'$.updatedAt',0),0 FROM json_each(?3)
    ), history AS (
      SELECT source,media,title,max(stamp,seq) seq FROM (
        SELECT *,row_number() OVER (PARTITION BY source,media ORDER BY stamp DESC,seq DESC) priority FROM progress
      ) WHERE priority=1
    ), catalog AS (
      SELECT raw.*,coalesce(h.title->>'$.finished',item->>'$.feature.remote.finished',0) finished,
        coalesce(h.title->>'$.position',item->>'$.feature.remote.position',0) position,
        coalesce(h.seq,0) recent, coalesce(h.title->>'$.version',item->>'$.feature.remote.version') saved,
        lower(media || ' ' || (item->>'$.name') || ' ' || coalesce(item->>'$.detail','')) specs
      FROM raw LEFT JOIN history h USING(source,media)
      WHERE coalesce(?1->>'$.source','') IN ('',source)
    ), matches AS (
      SELECT *, CASE WHEN (?1->>'$.resolution' IS NOT NULL OR ?1->>'$.codec' IS NOT NULL OR ?1->>'$.hdr') AND json_array_length(versions)>0
        THEN (SELECT value->>'$.id' FROM json_each(versions) WHERE
          (?1->>'$.resolution' IS NULL OR cast(?1->>'$.resolution' AS integer)=value->>'$.height' OR
            (?1->>'$.resolution'='2160' AND value->>'$.width' IN (3840,4096))) AND
          (?1->>'$.codec' IS NULL OR replace(replace(replace(lower(value->>'$.codec'),'.',''),'h265','hevc'),'h264','avc')=lower(?1->>'$.codec')) AND
          (NOT coalesce(?1->>'$.hdr',0) OR lower(value->>'$.info.range') LIKE '%hdr%' OR lower(value->>'$.info.range') LIKE '%dolby vision%' OR lower(value->>'$.info.range') LIKE '%dovi%')
          LIMIT 1) ELSE '' END edition FROM catalog WHERE
      (coalesce(?1->>'$.year',0)=0 OR yr=cast(?1->>'$.year' AS integer)) AND
      (coalesce(?1->>'$.rating',0)=0 OR item->>'$.feature.rating'>=cast(?1->>'$.rating' AS real)) AND
      (coalesce(?1->>'$.minutes',0)=0 OR item->>'$.feature.minutes' BETWEEN 1 AND cast(?1->>'$.minutes' AS integer)) AND
      (coalesce(?1->>'$.genre','')='' OR EXISTS(SELECT 1 FROM json_each(item,'$.feature.genres') WHERE lower(value)=lower(?1->>'$.genre'))) AND
      (coalesce(?1->>'$.country','')='' OR EXISTS(SELECT 1 FROM json_each(item,'$.feature.countries') WHERE lower(value)=lower(?1->>'$.country'))) AND
      (coalesce(?1->>'$.person','')='' OR EXISTS(SELECT 1 FROM json_each(item,'$.feature.credits') WHERE lower(value->>'$.name')=lower(?1->>'$.person')
        AND (?1->>'$.director' IS NULL OR value->>'$.director'=?1->>'$.director'))) AND
      (?1->>'$.exclude' IS NULL OR source<>?1->>'$.exclude') AND
      (coalesce(?1->>'$.text','')='' OR instr(lower(item->>'$.name'),lower(?1->>'$.text'))>0) AND
      (json_array_length(versions)>0 OR (
      (coalesce(?1->>'$.resolution','')='' OR instr(specs,(?1->>'$.resolution')||'p')>0 OR (?1->>'$.resolution'='2160' AND instr(specs,'4k')>0)) AND
      (NOT coalesce(?1->>'$.hdr',0) OR instr(specs,'hdr') OR instr(specs,'dolby vision') OR instr(specs,'dovi')) AND
      (coalesce(?1->>'$.codec','')='' OR instr(replace(replace(replace(replace(specs,'.',''),'x26','h26'),'h265','hevc'),'h264','avc'),lower(?1->>'$.codec'))>0))) AND
      CASE ?1->>'$.status' WHEN 'new' THEN finished=0 AND position=0 WHEN 'finished' THEN finished WHEN 'started' THEN position>0 AND NOT finished ELSE 1 END
    ), filtered AS (
        SELECT *,coalesce(nullif(edition,''),saved) version FROM matches WHERE edition IS NOT NULL
    )
    "#;
    let tail = if filter["series"] == true {
        r#", shows AS (
         SELECT *, CASE WHEN item->>'$.feature.seasonKey' LIKE 'season:%:%'
            THEN 'id:'||substr(item->>'$.feature.seasonKey',8,instr(substr(item->>'$.feature.seasonKey',8),':')-1)
            ELSE 'name:'||series END identity
         FROM filtered WHERE series IS NOT NULL AND season>0 AND episode>0
         AND instr(item->>'$.name','番外')=0 AND instr(item->>'$.name','特别篇')=0
         AND instr(item->>'$.name','特別篇')=0 AND lower(item->>'$.name') NOT LIKE 'special %'
         AND lower(item->>'$.name') NOT GLOB 'sp[ ._0-9-]*' AND lower(item->>'$.name') NOT LIKE 'oad %'
         AND lower(item->>'$.name') NOT LIKE 'ova %' AND lower(item->>'$.name') NOT LIKE 'extra %'
        ), copies AS (
         SELECT *,row_number() OVER (PARTITION BY source,identity,season,episode ORDER BY recent DESC,finished DESC,position DESC,media) priority FROM shows
        ), seasons AS (
         SELECT *,row_number() OVER (PARTITION BY source,identity,season ORDER BY finished,position>0 DESC,recent DESC,episode,media) pick,
         sum(NOT finished) OVER (PARTITION BY source,identity,season) remaining,
         count(*) OVER (PARTITION BY source,identity,season) total,
         max(episode) OVER (PARTITION BY source,identity,season) latest,
         max(max(recent,finished,position>0)) OVER (PARTITION BY source,identity) watched
         FROM copies WHERE priority=1
        )
        SELECT json_object('id',source,'item',json(item),'version',version,'series',series,'season',season,
          'episode',episode,'remaining',remaining,'latest',latest,'gaps',latest-total)
        FROM seasons WHERE pick=1 AND remaining>0 AND watched>0
        ORDER BY watched DESC,series,season,source LIMIT 61 OFFSET ?2"#
    } else {
        r#", visited AS MATERIALIZED (
          SELECT item FROM catalog WHERE recent>0 AND ?1->>'$.tonight' ORDER BY recent DESC LIMIT 20
        ), interests AS MATERIALIZED (
          SELECT value genre,count(*) weight FROM visited,
             json_each(visited.item,'$.feature.genres') GROUP BY value
        ), favorites AS MATERIALIZED (
          SELECT value->>'$.name' person,sum(1+coalesce(value->>'$.director',0)) weight FROM visited,
            json_each(visited.item,'$.feature.credits') GROUP BY person
        )
        SELECT json_object('id',source,'item',json(CASE WHEN ?1->>'$.queue' THEN
            json_object('key',media,'name',item->>'$.name','detail',item->>'$.detail','folder',0,'artKey',item->>'$.artKey',
              'feature',json_object('seasonKey',item->>'$.feature.seasonKey','seasonNumber',season,'tags',item->'$.feature.tags','cover',item->>'$.feature.cover','backdrop',item->>'$.feature.backdrop'))
            ELSE item END),'version',version,'series',series,'season',season,'episode',episode)
          FROM filtered WHERE NOT coalesce(?1->>'$.tonight',0) OR (episode IS NULL AND NOT finished AND position=0)
          ORDER BY CASE WHEN ?1->>'$.tonight' THEN coalesce((SELECT sum(weight) FROM json_each(filtered.item,'$.feature.genres') JOIN interests ON genre=value),0)
            +coalesce((SELECT sum(weight) FROM json_each(filtered.item,'$.feature.credits') JOIN favorites ON person=value->>'$.name'),0)+abs(random()%10) END DESC,
          lower(item->>'$.name'),source,media LIMIT CASE WHEN ?1->>'$.queue' THEN -1 ELSE 61 END OFFSET ?2"#
    };
    let mut statement = db.prepare(&format!("{sql}{tail}")).map_err(|_| "storage")?;
    let rows = statement
        .query_map(params![rules, offset, updates], |row| {
            row.get::<_, String>(0)
        })
        .map_err(|_| "storage")?;
    rows.map(|row| serde_json::from_str(&row.map_err(|_| "storage")?).map_err(|_| "storage".into()))
        .collect()
}
