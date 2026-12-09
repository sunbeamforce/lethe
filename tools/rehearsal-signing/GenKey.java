// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
import org.bouncycastle.bcpg.*;
import org.bouncycastle.bcpg.sig.*;
import org.bouncycastle.openpgp.*;
import org.bouncycastle.openpgp.operator.*;
import org.bouncycastle.openpgp.operator.bc.*;
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator;
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters;
import java.io.*;
import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.Date;

/** Throwaway OpenPGP key for rehearsals only: writes an armored secret key (TSK) to args[0]. Never used for a release. */
public class GenKey {
    public static void main(String[] a) throws Exception {
        RSAKeyPairGenerator g = new RSAKeyPairGenerator();
        g.init(new RSAKeyGenerationParameters(BigInteger.valueOf(0x10001), new SecureRandom(), 3072, 12));
        PGPKeyPair master = new BcPGPKeyPair(PublicKeyAlgorithmTags.RSA_GENERAL, g.generateKeyPair(), new Date());
        PGPSignatureSubpacketGenerator sg = new PGPSignatureSubpacketGenerator();
        sg.setKeyFlags(false, KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER);
        PGPDigestCalculator sha1 = new BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1);
        PGPKeyRingGenerator ring = new PGPKeyRingGenerator(PGPSignature.POSITIVE_CERTIFICATION, master, "Lethe rehearsal key (throwaway) <rehearsal@example.invalid>", sha1, sg.generate(), null,
            new BcPGPContentSignerBuilder(master.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256),
            new BcPBESecretKeyEncryptorBuilder(PGPEncryptedData.AES_256, sha1).build(a[1].toCharArray()));
        try (ArmoredOutputStream out = new ArmoredOutputStream(new FileOutputStream(a[0]))) { ring.generateSecretKeyRing().encode(out); }
        System.out.println("wrote " + a[0]);
    }
}
