package eu.kanade.tachiyomi.data.translation;

import java.io.*;
import java.net.*;
import java.security.*;
import java.nio.charset.StandardCharsets;
import javax.crypto.*;
import javax.crypto.spec.*;
import java.util.Arrays;

public final class VisionLink {
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static Cipher cipher(int mode, SecretKeySpec key, byte[] iv) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode,key,new GCMParameterSpec(128,iv));
        return c;
    }
    public static String send(String host,String code,String json) throws Exception {
        String[] parts=host.split("[.]",-1);
        if(parts.length!=4)throw new IOException("ip");
        if(!code.matches("[A-Z2-7]{20}")) throw new IOException("pair");
        byte[] ip=new byte[4];
        for(int i=0;i<4;i++){
            if(!parts[i].matches("0|[1-9][0-9]{0,2}")||Integer.parseInt(parts[i])>255)throw new IOException("ip");
            ip[i]=(byte)Integer.parseInt(parts[i]);
        }
        if(!InetAddress.getByAddress(ip).isSiteLocalAddress() && !(ip[0]==100 && (ip[1]&192)==64))throw new IOException("lan");
        SecretKeySpec key=new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(bytes("manyu-v1:"+code)),"AES");
        byte[] id=new byte[12];new SecureRandom().nextBytes(id);
        Cipher c=cipher(Cipher.ENCRYPT_MODE,key,id);
        c.updateAAD(bytes("manyu-request"));
        byte[] payload=c.doFinal(bytes(json));
        HttpURLConnection conn=(HttpURLConnection)new URL("http://"+host+":18763/page").openConnection(Proxy.NO_PROXY);
        try{
            conn.setConnectTimeout(5000);conn.setReadTimeout(json.equals("{}")?6500:155000);
            conn.setInstanceFollowRedirects(false);conn.setUseCaches(false);
            conn.setRequestMethod("POST");conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type","application/octet-stream");
            conn.setFixedLengthStreamingMode(payload.length+12);
            try(OutputStream out=conn.getOutputStream()){out.write(id);out.write(payload);}
            if(conn.getResponseCode()!=200)throw new IOException("HTTP "+conn.getResponseCode());
            int n=conn.getContentLength();
            if(n<28||n>262144)throw new IOException("length");
            byte[] reply=new byte[n];
            try(DataInputStream in=new DataInputStream(conn.getInputStream())){in.readFully(reply);}
            Cipher d=cipher(Cipher.DECRYPT_MODE,key,Arrays.copyOf(reply,12));
            d.updateAAD(bytes("manyu-reply"));d.updateAAD(id);
            return new String(d.doFinal(reply,12,n-12),StandardCharsets.UTF_8);
        }finally{conn.disconnect();}
    }
}
