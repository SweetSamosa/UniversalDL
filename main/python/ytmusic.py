from ytmusicapi import YTMusic
import json

def search(query):
    try:
        ytmusic = YTMusic()
        results = ytmusic.search(query, filter="songs")
        out = []
        for r in results[:15]:
            video_id = r.get("videoId", "")
            if not video_id:
                continue

            artists = r.get("artists", [])
            subtitle = ", ".join(a.get("name", "") for a in artists) if artists else ""

            thumbnails = r.get("thumbnails", [])
            thumb = thumbnails[-1].get("url", "") if thumbnails else ""

            out.append({
                "id": video_id,
                "title": r.get("title", ""),
                "subtitle": subtitle,
                "thumbnail": thumb,
                "url": f"https://music.youtube.com/watch?v={video_id}"
            })
        return json.dumps(out)
    except Exception as e:
        return json.dumps([])
