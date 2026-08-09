package com.tingfeng.webdav.client.uil;

import cn.hutool.core.io.FileUtil;

import java.util.HashMap;
import java.util.Map;

public class MimeType {
    private static Map<String,String> mappings = new HashMap<>();
    static {
        mappings.put("abs", "audio/x-mpeg");
        mappings.put("ai", "application/postscript");
        mappings.put("aif", "audio/x-aiff");
        mappings.put("aifc", "audio/x-aiff");
        mappings.put("aiff", "audio/x-aiff");
        mappings.put("aim", "application/x-aim");
        mappings.put("art", "image/x-jg");
        mappings.put("asf", "video/x-ms-asf");
        mappings.put("asx", "video/x-ms-asf");
        mappings.put("au", "audio/basic");
        mappings.put("avi", "video/x-msvideo");
        mappings.put("avx", "video/x-rad-screenplay");
        mappings.put("bcpio", "application/x-bcpio");
        mappings.put("bin", "application/octet-stream");
        mappings.put("bmp", "image/bmp");
        mappings.put("body", "text/html");
        mappings.put("cdf", "application/x-cdf");
        mappings.put("cer", "application/pkix-cert");
        mappings.put("class", "application/java");
        mappings.put("cpio", "application/x-cpio");
        mappings.put("csh", "application/x-csh");
        mappings.put("css", "text/css");
        mappings.put("dib", "image/bmp");
        mappings.put("doc", "application/msword");
        mappings.put("dtd", "application/xml-dtd");
        mappings.put("dv", "video/x-dv");
        mappings.put("dvi", "application/x-dvi");
        mappings.put("eot", "application/vnd.ms-fontobject");
        mappings.put("eps", "application/postscript");
        mappings.put("etx", "text/x-setext");
        mappings.put("exe", "application/octet-stream");
        mappings.put("gif", "image/gif");
        mappings.put("gtar", "application/x-gtar");
        mappings.put("gz", "application/x-gzip");
        mappings.put("hevc", "video/hevc");
        mappings.put("hdf", "application/x-hdf");
        mappings.put("hqx", "application/mac-binhex40");
        mappings.put("htc", "text/x-component");
        mappings.put("htm", "text/html");
        mappings.put("html", "text/html");
        mappings.put("ief", "image/ief");
        mappings.put("jad", "text/vnd.sun.j2me.app-descriptor");
        mappings.put("jar", "application/java-archive");
        mappings.put("java", "text/x-java-source");
        mappings.put("jnlp", "application/x-java-jnlp-file");
        mappings.put("jpe", "image/jpeg");
        mappings.put("jpeg", "image/jpeg");
        mappings.put("jpg", "image/jpeg");
        mappings.put("js", "application/javascript");
        mappings.put("jsf", "text/plain");
        mappings.put("json", "application/json");
        mappings.put("jspf", "text/plain");
        mappings.put("kar", "audio/midi");
        mappings.put("latex", "application/x-latex");
        mappings.put("m3u", "audio/x-mpegurl");
        mappings.put("mac", "image/x-macpaint");
        mappings.put("man", "text/troff");
        mappings.put("mathml", "application/mathml+xml");
        mappings.put("me", "text/troff");
        mappings.put("mid", "audio/midi");
        mappings.put("midi", "audio/midi");
        mappings.put("mif", "application/x-mif");
        mappings.put("mov", "video/quicktime");
        mappings.put("movie", "video/x-sgi-movie");
        mappings.put("mp1", "audio/mpeg");
        mappings.put("mp2", "audio/mpeg");
        mappings.put("mp3", "audio/mpeg");
        mappings.put("mp4", "video/mp4");
        mappings.put("mkv", "video/x-matroska");
        mappings.put("av1", "video/x-matroska");
        mappings.put("mpa", "audio/mpeg");
        mappings.put("mpe", "video/mpeg");
        mappings.put("mpeg", "video/mpeg");
        mappings.put("mpega", "audio/x-mpeg");
        mappings.put("mpg", "video/mpeg");
        mappings.put("mpv2", "video/mpeg2");
        mappings.put("ms", "application/x-wais-source");
        mappings.put("nc", "application/x-netcdf");
        mappings.put("oda", "application/oda");
        mappings.put("odb", "application/vnd.oasis.opendocument.database");
        mappings.put("odc", "application/vnd.oasis.opendocument.chart");
        mappings.put("odf", "application/vnd.oasis.opendocument.formula");
        mappings.put("odg", "application/vnd.oasis.opendocument.graphics");
        mappings.put("odi", "application/vnd.oasis.opendocument.image");
        mappings.put("odm", "application/vnd.oasis.opendocument.text-master");
        mappings.put("odp", "application/vnd.oasis.opendocument.presentation");
        mappings.put("ods", "application/vnd.oasis.opendocument.spreadsheet");
        mappings.put("odt", "application/vnd.oasis.opendocument.text");
        mappings.put("otg", "application/vnd.oasis.opendocument.graphics-template");
        mappings.put("oth", "application/vnd.oasis.opendocument.text-web");
        mappings.put("otp", "application/vnd.oasis.opendocument.presentation-template");
        mappings.put("ots", "application/vnd.oasis.opendocument.spreadsheet-template ");
        mappings.put("ott", "application/vnd.oasis.opendocument.text-template");
        mappings.put("ogx", "application/ogg");
        mappings.put("ogv", "video/ogg");
        mappings.put("oga", "audio/ogg");
        mappings.put("ogg", "audio/ogg");
        mappings.put("otf", "application/x-font-opentype");
        mappings.put("spx", "audio/ogg");
        mappings.put("flac", "audio/flac");
        mappings.put("anx", "application/annodex");
        mappings.put("axa", "audio/annodex");
        mappings.put("axv", "video/annodex");
        mappings.put("xspf", "application/xspf+xml");
        mappings.put("pbm", "image/x-portable-bitmap");
        mappings.put("pct", "image/pict");
        mappings.put("pdf", "application/pdf");
        mappings.put("pgm", "image/x-portable-graymap");
        mappings.put("pic", "image/pict");
        mappings.put("pict", "image/pict");
        mappings.put("pls", "audio/x-scpls");
        mappings.put("png", "image/png");
        mappings.put("pnm", "image/x-portable-anymap");
        mappings.put("pnt", "image/x-macpaint");
        mappings.put("ppm", "image/x-portable-pixmap");
        mappings.put("ppt", "application/vnd.ms-powerpoint");
        mappings.put("pps", "application/vnd.ms-powerpoint");
        mappings.put("ps", "application/postscript");
        mappings.put("psd", "image/vnd.adobe.photoshop");
        mappings.put("qt", "video/quicktime");
        mappings.put("qti", "image/x-quicktime");
        mappings.put("qtif", "image/x-quicktime");
        mappings.put("ras", "image/x-cmu-raster");
        mappings.put("rdf", "application/rdf+xml");
        mappings.put("rgb", "image/x-rgb");
        mappings.put("rm", "application/vnd.rn-realmedia");
        mappings.put("roff", "text/troff");
        mappings.put("rtf", "application/rtf");
        mappings.put("rtx", "text/richtext");
        mappings.put("sfnt", "application/font-sfnt");
        mappings.put("sh", "application/x-sh");
        mappings.put("shar", "application/x-shar");
        mappings.put("sit", "application/x-stuffit");
        mappings.put("snd", "audio/basic");
        mappings.put("src", "application/x-wais-source");
        mappings.put("sv4cpio", "application/x-sv4cpio");
        mappings.put("sv4crc", "application/x-sv4crc");
        mappings.put("svg", "image/svg+xml");
        mappings.put("svgz", "image/svg+xml");
        mappings.put("swf", "application/x-shockwave-flash");
        mappings.put("t", "text/troff");
        mappings.put("tar", "application/x-tar");
        mappings.put("tcl", "application/x-tcl");
        mappings.put("tex", "application/x-tex");
        mappings.put("texi", "application/x-texinfo");
        mappings.put("texinfo", "application/x-texinfo");
        mappings.put("tif", "image/tiff");
        mappings.put("tiff", "image/tiff");
        mappings.put("tr", "text/troff");
        mappings.put("tsv", "text/tab-separated-values");
        mappings.put("ttf", "application/x-font-ttf");
        mappings.put("txt", "text/plain");
        mappings.put("ulw", "audio/basic");
        mappings.put("ustar", "application/x-ustar");
        mappings.put("vxml", "application/voicexml+xml");
        mappings.put("xbm", "image/x-xbitmap");
        mappings.put("xht", "application/xhtml+xml");
        mappings.put("xhtml", "application/xhtml+xml");
        mappings.put("xls", "application/vnd.ms-excel");
        mappings.put("xml", "application/xml");
        mappings.put("xpm", "image/x-xpixmap");
        mappings.put("xsl", "application/xml");
        mappings.put("xslt", "application/xslt+xml");
        mappings.put("xul", "application/vnd.mozilla.xul+xml");
        mappings.put("xwd", "image/x-xwindowdump");
        mappings.put("vsd", "application/vnd.visio");
        mappings.put("wav", "audio/x-wav");
        mappings.put("wbmp", "image/vnd.wap.wbmp");
        mappings.put("wml", "text/vnd.wap.wml");
        mappings.put("wmlc", "application/vnd.wap.wmlc");
        mappings.put("wmls", "text/vnd.wap.wmlsc");
        mappings.put("wmlscriptc", "application/vnd.wap.wmlscriptc");
        mappings.put("wmv", "video/x-ms-wmv");
        mappings.put("woff", "application/font-woff");
        mappings.put("woff2", "application/font-woff2");
        mappings.put("wrl", "model/vrml");
        mappings.put("wspolicy", "application/wspolicy+xml");
        mappings.put("z", "application/x-compress");
        mappings.put("zip", "application/zip");

        // ═══════════ 音频 ═══════════
        mappings.put("aac", "audio/aac");
        mappings.put("wma", "audio/x-ms-wma");
        mappings.put("m4a", "audio/mp4");
        mappings.put("m4b", "audio/mp4");
        mappings.put("m4p", "audio/mp4");
        mappings.put("opus", "audio/opus");
        mappings.put("amr", "audio/amr");
        mappings.put("ape", "audio/x-ape");
        mappings.put("wv", "audio/x-wavpack");
        mappings.put("ra", "audio/x-pn-realaudio");
        mappings.put("ram", "audio/x-pn-realaudio");
        mappings.put("mka", "audio/x-matroska");
        mappings.put("ac3", "audio/ac3");
        mappings.put("eac3", "audio/eac3");
        mappings.put("dts", "audio/vnd.dts");
        mappings.put("caf", "audio/x-caf");
        mappings.put("aiff", "audio/x-aiff");
        mappings.put("aif", "audio/x-aiff");
        mappings.put("wav", "audio/x-wav");
        mappings.put("flac", "audio/flac");
        mappings.put("m4r", "audio/mp4");
        mappings.put("oga", "audio/ogg");
        mappings.put("ogg", "audio/ogg");
        mappings.put("opus", "audio/ogg");
        mappings.put("mp3", "audio/mpeg");
        mappings.put("mp2", "audio/mpeg");
        mappings.put("mp1", "audio/mpeg");
        mappings.put("mid", "audio/midi");
        mappings.put("midi", "audio/midi");
        mappings.put("m3u", "audio/x-mpegurl");
        mappings.put("m3u8", "audio/x-mpegurl");
        mappings.put("wpl", "application/vnd.ms-wpl");

        // ═══════════ 视频 ═══════════
        mappings.put("ts", "video/mp2t");
        mappings.put("m2ts", "video/mp2t");
        mappings.put("mts", "video/mp2t");
        mappings.put("flv", "video/x-flv");
        mappings.put("webm", "video/webm");
        mappings.put("m4v", "video/mp4");
        mappings.put("rmvb", "application/vnd.rn-realmedia");
        mappings.put("3gp", "video/3gpp");
        mappings.put("3g2", "video/3gpp2");
        mappings.put("f4v", "video/x-f4v");
        mappings.put("vob", "video/mpeg");
        mappings.put("divx", "video/x-msvideo");
        mappings.put("xvid", "video/x-msvideo");
        mappings.put("m2v", "video/mpeg");
        mappings.put("mxf", "application/mxf");
        mappings.put("mpeg2", "video/mpeg");
        mappings.put("mpg2", "video/mpeg");
        mappings.put("av1", "video/x-matroska");
        mappings.put("mkv", "video/x-matroska");
        mappings.put("hevc", "video/hevc");
        mappings.put("h265", "video/hevc");
        mappings.put("264", "video/h264");
        mappings.put("265", "video/h265");
        mappings.put("asf", "video/x-ms-asf");
        mappings.put("wmv", "video/x-ms-wmv");
        mappings.put("avi", "video/x-msvideo");
        mappings.put("mp4", "video/mp4");
        mappings.put("mov", "video/quicktime");
        mappings.put("qt", "video/quicktime");
        mappings.put("ogv", "video/ogg");
        mappings.put("rm", "application/vnd.rn-realmedia");
        mappings.put("mpe", "video/mpeg");
        mappings.put("mpeg", "video/mpeg");
        mappings.put("mpg", "video/mpeg");
        mappings.put("mpv2", "video/mpeg2");
        mappings.put("dv", "video/x-dv");

        // ═══════════ 文本 ═══════════
        mappings.put("md", "text/markdown");
        mappings.put("markdown", "text/markdown");
        mappings.put("log", "text/plain");
        mappings.put("ini", "text/plain");
        mappings.put("cfg", "text/plain");
        mappings.put("conf", "text/plain");
        mappings.put("config", "text/plain");
        mappings.put("properties", "text/plain");
        mappings.put("csv", "text/csv");
        mappings.put("yaml", "text/yaml");
        mappings.put("yml", "text/yaml");
        mappings.put("srt", "text/srt");
        mappings.put("ass", "text/x-ssa");
        mappings.put("ssa", "text/x-ssa");
        mappings.put("vtt", "text/vtt");
        mappings.put("nfo", "text/plain");
        mappings.put("bat", "text/plain");
        mappings.put("sh", "text/x-shellscript");
        mappings.put("py", "text/x-python");
        mappings.put("rb", "text/x-ruby");
        mappings.put("pl", "text/x-perl");
        mappings.put("php", "text/x-php");
        mappings.put("sql", "text/x-sql");
        mappings.put("c", "text/x-c");
        mappings.put("h", "text/x-c");
        mappings.put("cpp", "text/x-c");
        mappings.put("hpp", "text/x-c");
        mappings.put("java", "text/x-java-source");
        mappings.put("js", "application/javascript");
        mappings.put("tsx", "text/typescript");
        mappings.put("css", "text/css");
        mappings.put("less", "text/less");
        mappings.put("scss", "text/x-scss");

        // ═══════════ 图片 ═══════════
        mappings.put("webp", "image/webp");
        mappings.put("ico", "image/x-icon");
        mappings.put("heic", "image/heic");
        mappings.put("heif", "image/heif");
        mappings.put("avif", "image/avif");
        mappings.put("jfif", "image/jpeg");
        mappings.put("pjpeg", "image/jpeg");
        mappings.put("apng", "image/png");

        // ═══════════ 文档/其他 ═══════════
        mappings.put("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        mappings.put("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        mappings.put("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation");
        mappings.put("epub", "application/epub+zip");
        mappings.put("mobi", "application/x-mobipocket-ebook");
        mappings.put("torrent", "application/x-bittorrent");
        mappings.put("apk", "application/vnd.android.package-archive");
        mappings.put("7z", "application/x-7z-compressed");
        mappings.put("rar", "application/vnd.rar");
        mappings.put("cab", "application/vnd.ms-cab-compressed");
        mappings.put("iso", "application/x-iso9660-image");
        mappings.put("bak", "application/octet-stream");
        mappings.put("sqlite", "application/vnd.sqlite3");
        mappings.put("db", "application/vnd.sqlite3");
    }

    public static String getType(String extensionName,String defaultStr){
        return mappings.getOrDefault(extensionName,defaultStr);
    }

    public static String getTypeByPath(String path,String defaultStr){
        return getType(FileUtil.extName(path),defaultStr);
    }

    /**
     * 是否为视频类型（含 rm/rmvb 等非 video/ 前缀的视频封装格式）
     * @param extensionName
     * @return
     */
    public static boolean isVideo(String extensionName){
        String type = mappings.getOrDefault(extensionName, "");
        if(type.startsWith("video/")){
            return true;
        }
        return "application/vnd.rn-realmedia".equals(type);
    }

    /**
     * 是否为音频类型
     * @param extensionName
     * @return
     */
    public static boolean isAudio(String extensionName){
        return mappings.getOrDefault(extensionName, "").startsWith("audio/");
    }
}
