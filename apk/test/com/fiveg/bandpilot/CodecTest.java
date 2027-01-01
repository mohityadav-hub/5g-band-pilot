package com.fiveg.bandpilot;
import java.util.*;
public class CodecTest {
  public static void main(String[] a) throws Exception {
    long[] lte = BandProtocol.mask(4, Arrays.asList(5,3,40));
    long[] sa = BandProtocol.mask(8, Arrays.asList(28,78));
    long[] nsa = BandProtocol.mask(8, Arrays.asList(78));
    byte[] p = BandProtocol.build(0x1122334455667788L, 3, lte, sa, nsa);
    if (p.length != 168) throw new AssertionError("len " + p.length);
    BandProtocol.Payload x = BandProtocol.parse(p);
    if (x.version != 3 || x.flags != 0x1122334455667788L) throw new AssertionError("header");
    if (!BandProtocol.hasBand(x.lte, 5) || !BandProtocol.hasBand(x.lte, 3) || !BandProtocol.hasBand(x.lte, 40)) throw new AssertionError("lte bands");
    if (BandProtocol.hasBand(x.lte, 1) || BandProtocol.hasBand(x.lte, 28)) throw new AssertionError("lte extra");
    if (!BandProtocol.hasBand(x.sa, 28) || !BandProtocol.hasBand(x.sa, 78) || BandProtocol.hasBand(x.sa, 1)) throw new AssertionError("sa bands");
    if (!BandProtocol.hasBand(x.nsa, 78) || BandProtocol.hasBand(x.nsa, 28)) throw new AssertionError("nsa bands");
    byte[] q = BandProtocol.build(7L, 2, lte, new long[8], new long[8]);
    BandProtocol.Payload y = BandProtocol.parse(q);
    if (q.length != 40 || y.version != 2 || y.flags != 7L || !BandProtocol.hasBand(y.lte, 40)) throw new AssertionError("v2");
    long[] m = BandProtocol.mask(8, Arrays.asList(78));
    if (m[1] != (1L << 13) || m[0] != 0) throw new AssertionError("band 78 bit");
    if (BandProtocol.mask(8, new ArrayList<Integer>()).length != 8) throw new AssertionError("empty mask");
    if (!Arrays.equals(BandProtocol.hexToBytes(BandProtocol.bytesToHex(p)), p)) throw new AssertionError("hex");
    // bytes layout check: flags at 0, lte[0] at 8, sa[0] at 40, nsa[0] at 104 (little endian)
    if ((p[8] & 0xff) != 0x14 || (p[9] & 0xff) != 0 || (p[12] & 0xff) != 0x80 || (p[40] & 0xff) != 0 || (p[43] & 0xff) != 8 || (p[48] & 0xff) != 0 || (p[49] & 0xff) != 0x20 || (p[112] & 0xff) != 0 || (p[113] & 0xff) != 0x20) throw new AssertionError("offsets");
    System.out.println("CODEC ALL PASS");
  }
}
