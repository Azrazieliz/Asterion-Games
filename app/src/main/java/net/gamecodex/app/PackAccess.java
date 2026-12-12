package net.gamecodex.app;

import android.content.res.AssetManager;
import android.net.Uri;
import android.webkit.WebResourceResponse;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.*;

final class PackAccess {
    static byte[] script(File root) throws IOException {
        File json=new File(root,"data/catalog.json");
        File file=json.isFile()?json:new File(root,"data/catalog.js");
        String raw=new String(Files.readAllBytes(file.toPath()),StandardCharsets.UTF_8).trim();
        if(!json.isFile()) {
            if(!raw.startsWith("window.CODEX_CATALOG")) throw new IOException("Unknown catalogue wrapper");
            raw=raw.substring(raw.indexOf('=')+1).trim();
            if(raw.endsWith(";")) raw=raw.substring(0,raw.length()-1);
        }
        try {
            JSONTokener input=new JSONTokener(raw);
            JSONObject catalog=new JSONObject(input);
            if(input.nextClean()!=0 || !catalog.has("entities")) throw new IOException("Invalid catalogue");
            return ("window.CODEX_CATALOG="+catalog+";").getBytes(StandardCharsets.UTF_8);
        } catch(JSONException e) { throw new IOException("Invalid catalogue data",e); }
    }

    static WebResourceResponse resolve(Uri uri,File root,AssetManager assets) {
        try {
            if ("file".equals(uri.getScheme()) && uri.getPath()!=null) {
                File target=new File(uri.getPath()).getCanonicalFile();
                String prefix=root.getCanonicalPath()+File.separator;
                if(target.getPath().startsWith(prefix)) {
                    String path=target.getPath().substring(prefix.length());
                    switch(path) {
                        case "index.html": case "styles.css": case "app.js": case "core.js":
                        case "browser.js": case "detail.js": case "optimizer_worker.js": case "brand-mark.svg":
                            String type=path.endsWith(".js")?"application/javascript":path.endsWith(".css")?
                                "text/css":path.endsWith(".svg")?"image/svg+xml":"text/html";
                            return new WebResourceResponse(type,"UTF-8",assets.open("codex/"+path));
                        case "data/catalog.js":
                            return new WebResourceResponse("application/javascript","UTF-8",new ByteArrayInputStream(script(root)));
                        case "data/catalog.json":
                            return new WebResourceResponse("application/json","UTF-8",new FileInputStream(target));
                        default:
                            String mime=java.net.URLConnection.guessContentTypeFromName(path);
                            if(path.endsWith(".webp")) mime="image/webp";
                            if(mime!=null && mime.startsWith("image/") && !mime.contains("svg"))
                                return new WebResourceResponse(mime,null,new FileInputStream(target));
                    }
                }
            }
        } catch(IOException ignored) {}
        return new WebResourceResponse("text/plain","UTF-8",new ByteArrayInputStream(new byte[0]));
    }
}
