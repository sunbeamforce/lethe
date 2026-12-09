// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
import org.bouncycastle.openpgp.*;
import org.bouncycastle.openpgp.jcajce.JcaPGPObjectFactory;
import org.bouncycastle.openpgp.operator.jcajce.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
public class Verify {
    public static void main(String[] a) throws Exception {
        java.security.Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
        PGPSecretKeyRingCollection sk = new PGPSecretKeyRingCollection(PGPUtil.getDecoderStream(new FileInputStream(a[0])), new JcaKeyFingerprintCalculator());
        PGPPublicKey pub = sk.getKeyRings().next().getPublicKey();
        int ok = 0, bad = 0;
        try (var walk = Files.walk(Path.of(a[1]))) {
            for (Path asc : (Iterable<Path>) walk.filter(p -> p.toString().endsWith(".asc"))::iterator) {
                Path data = Path.of(asc.toString().substring(0, asc.toString().length() - 4));
                PGPSignatureList sl = (PGPSignatureList) new JcaPGPObjectFactory(PGPUtil.getDecoderStream(Files.newInputStream(asc))).nextObject();
                PGPSignature sig = sl.get(0); sig.init(new JcaPGPContentVerifierBuilderProvider().setProvider("BC"), pub);
                sig.update(Files.readAllBytes(data));
                if (sig.verify()) ok++; else { bad++; System.out.println("BAD " + data); }
            }
        }
        System.out.println("signatures verified: " + ok + ", bad: " + bad + ", key id " + Long.toHexString(pub.getKeyID()));
    }
}
