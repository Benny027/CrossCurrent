import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.*;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** A real Minecraft account, checked with Mojang. */
record Account(UUID uuid, String name, List<Property> properties) {
    /** For example the skin, signed by Mojang so nobody can change it. */
    record Property(String name, String value, String signature) {}

    static final String MOJANG = "https://sessionserver.mojang.com";
    static final KeyPair KEYS = keys();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static KeyPair keys() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(1024); // What Minecraft uses.
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] decrypt(byte[] data) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.DECRYPT_MODE, KEYS.getPrivate());
            return cipher.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IOException("Bad encryption", e);
        }
    }

    /** The player's game told Mojang this number, and Mojang tells it to us only if the account is really theirs. */
    static String joinNumber(byte[]... parts) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            for (byte[] part : parts) sha.update(part);
            return new BigInteger(sha.digest()).toString(16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Empty if Mojang says that this player didn't just log in here. */
    static Optional<Account> check(String sessionServer, String name, byte[] secret) throws IOException {
        if (!name.matches("[A-Za-z0-9_]{1,16}")) return Optional.empty();
        URI uri = URI.create(sessionServer + "/session/minecraft/hasJoined?username=" + name
                + "&serverId=" + joinNumber(secret, KEYS.getPublic().getEncoded()));
        HttpResponse<String> answer;
        try {
            answer = HTTP.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
        if (answer.statusCode() == 204 || answer.statusCode() == 403) return Optional.empty();
        if (answer.statusCode() != 200) throw new IOException("Mojang answered " + answer.statusCode());
        String json = answer.body();
        String id = text(json, "id");
        List<Property> properties = new ArrayList<>();
        // Enough for this one answer. The real gateway needs a real JSON reader.
        Matcher m = Pattern.compile("\\{[^{}]*\"value\"[^{}]*}").matcher(json);
        while (m.find()) properties.add(new Property(text(m.group(), "name"), text(m.group(), "value"), text(m.group(), "signature")));
        if (id == null || id.length() != 32) throw new IOException("Strange answer from Mojang");
        UUID uuid = new UUID(Long.parseUnsignedLong(id.substring(0, 16), 16), Long.parseUnsignedLong(id.substring(16), 16));
        return Optional.of(new Account(uuid, text(json, "name"), properties));
    }

    private static String text(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Vouches for the player to a server, in the format that Paper knows from the Velocity proxy. It's signed with
     * a secret that only the gateway and the servers have.
     */
    byte[] vouch(byte[] secret, String address) {
        Net.Out out = new Net.Out().varInt(4).string(address).put(d -> {
            d.writeLong(uuid.getMostSignificantBits());
            d.writeLong(uuid.getLeastSignificantBits());
        }).string(name).varInt(properties.size());
        for (Property p : properties) {
            out.string(p.name).string(p.value).put(d -> d.writeBoolean(p.signature != null));
            if (p.signature != null) out.string(p.signature);
        }
        byte[] data = out.done();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] signature = mac.doFinal(data);
            return ByteBuffer.allocate(signature.length + data.length).put(signature).put(data).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
