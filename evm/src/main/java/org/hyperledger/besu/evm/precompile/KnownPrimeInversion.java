/*
 * Copyright contributors to Besu.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.hyperledger.besu.evm.precompile;

import java.math.BigInteger;

/**
 * MODEXP calls that invert a value modulo a well-known prime, which is how contracts invert field
 * elements and nearly every MODEXP call on mainnet: for a prime p, base^(p - 2) mod p is the
 * inverse of the base, or zero when p divides it. They are answered with a variable-time
 * Bernstein-Yang inversion, which is an order of magnitude faster than the exponentiation; the
 * inputs are public, so variable time is fine.
 */
final class KnownPrimeInversion {

  private static final long M62 = -1L >>> 2;

  /**
   * Primes whose inversions contracts compute with MODEXP: the BN254 scalar and base fields, the
   * secp256k1 and P-256 base fields and group orders, and the BLS12-381 scalar field.
   */
  private static final Modulus[] KNOWN_PRIMES = {
    Modulus.of("30644e72e131a029b85045b68181585d2833e84879b9709143e1f593f0000001"),
    Modulus.of("30644e72e131a029b85045b68181585d97816a916871ca8d3c208c16d87cfd47"),
    Modulus.of("fffffffffffffffffffffffffffffffffffffffffffffffffffffffefffffc2f"),
    Modulus.of("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141"),
    Modulus.of("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff"),
    Modulus.of("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"),
    Modulus.of("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001"),
  };

  private KnownPrimeInversion() {}

  /**
   * Computes base^exponent mod modulus for the operands of a MODEXP input when the modulus is one
   * of the listed primes p and the exponent is p - 2, or returns null otherwise or when the base is
   * longer than 256 bits. Bytes beyond the end of the input count as zeros, as in the EVM's memory.
   *
   * @param input the precompile input
   * @param baseLength the declared length of the base
   * @param exponentLength the declared length of the exponent
   * @param modulusLength the declared length of the modulus, which is the length of the result
   * @return the result, {@code modulusLength} bytes, or null
   */
  static byte[] invertModuloKnownPrime(
      final byte[] input,
      final long baseLength,
      final long exponentLength,
      final long modulusLength) {
    final long baseOffset = BigIntegerModularExponentiationPrecompiledContract.BASE_OFFSET;
    if (baseOffset + baseLength + exponentLength + modulusLength > Integer.MAX_VALUE) {
      return null;
    }
    final int exponentOffset = (int) (baseOffset + baseLength);
    final int modulusOffset = (int) (exponentOffset + exponentLength);

    final long[] modulus = new long[4];
    if (!readLimbs(input, modulusOffset, (int) modulusLength, modulus)) {
      return null;
    }
    final Modulus prime = knownPrime(modulus);
    if (prime == null
        || !isPrimeMinusTwo(input, exponentOffset, (int) exponentLength, prime.limbs)) {
      return null;
    }
    final long[] base = new long[4];
    if (!readLimbs(input, (int) baseOffset, (int) baseLength, base)) {
      return null;
    }
    return toBytes(prime.inverseOrZero(base), (int) modulusLength);
  }

  private static Modulus knownPrime(final long[] modulus) {
    for (final Modulus prime : KNOWN_PRIMES) {
      final long[] p = prime.limbs;
      if (p[0] == modulus[0] && p[1] == modulus[1] && p[2] == modulus[2] && p[3] == modulus[3]) {
        return prime;
      }
    }
    return null;
  }

  private static boolean isPrimeMinusTwo(
      final byte[] input, final int offset, final int length, final long[] prime) {
    final long[] exponent = new long[4];
    if (!readLimbs(input, offset, length, exponent)) {
      return false;
    }
    // the low limb of every listed prime is at least 2, so p - 2 borrows nothing
    return exponent[0] == prime[0] - 2
        && exponent[1] == prime[1]
        && exponent[2] == prime[2]
        && exponent[3] == prime[3];
  }

  private static int byteAt(final byte[] input, final int index) {
    return index < input.length ? input[index] & 0xff : 0;
  }

  /**
   * Reads a big-endian operand into four little-endian limbs.
   *
   * @return false if the operand has more than 32 significant bytes
   */
  private static boolean readLimbs(
      final byte[] input, final int offset, final int length, final long[] limbs) {
    final int end = offset + length;
    int start = offset;
    final int scanEnd = Math.min(end, input.length);
    while (start < scanEnd && input[start] == 0) {
      start++;
    }
    if (start >= scanEnd) {
      // only zeros were present; any bytes past the input are zeros as well
      return true;
    }
    if (end - start > 32) {
      return false;
    }
    for (int i = end - 1, shift = 0; i >= start; i--, shift += 8) {
      limbs[shift >>> 6] |= (long) byteAt(input, i) << (shift & 63);
    }
    return true;
  }

  private static byte[] toBytes(final long[] value, final int length) {
    final byte[] out = new byte[length];
    for (int i = 0; i < Math.min(32, length); i++) {
      out[length - 1 - i] = (byte) (value[i >>> 3] >>> ((i & 7) << 3));
    }
    return out;
  }

  private static boolean isZero(final long[] a) {
    return (a[0] | a[1] | a[2] | a[3]) == 0;
  }

  /** a >= b for four little-endian limbs. */
  private static boolean greaterOrEqual(final long[] a, final long[] b) {
    for (int i = 3; i >= 0; i--) {
      if (a[i] != b[i]) {
        return Long.compareUnsigned(a[i], b[i]) > 0;
      }
    }
    return true;
  }

  /** a -= b for four little-endian limbs, ignoring the final borrow. */
  private static void subtract(final long[] a, final long[] b) {
    long borrow = 0;
    for (int i = 0; i < 4; i++) {
      final long ai = a[i];
      final long d = ai - b[i] - borrow;
      borrow = (Long.compareUnsigned(ai, b[i]) < 0 || (ai == b[i] && borrow != 0)) ? 1 : 0;
      a[i] = d;
    }
  }

  /** A prime modulus below 2^256 with what the inversion needs. */
  private static final class Modulus {
    final long[] limbs;

    /** The modulus as five signed 62-bit limbs. */
    private final long[] signed62;

    /** modulus^-1 mod 2^62. */
    private final long inverse62;

    private Modulus(final long[] limbs) {
      this.limbs = limbs;
      this.inverse62 = inverseMod2To64(limbs[0]) & M62;
      this.signed62 = toSigned62(limbs);
    }

    static Modulus of(final String hex) {
      final BigInteger value = new BigInteger(hex, 16);
      final long[] limbs = new long[4];
      for (int i = 0; i < 4; i++) {
        limbs[i] = value.shiftRight(64 * i).longValue();
      }
      return new Modulus(limbs);
    }

    /**
     * base^(p - 2) mod p for this modulus p, which is prime: the inverse of the base, or zero when
     * p divides the base.
     *
     * @param base the base, below 2^256
     */
    long[] inverseOrZero(final long[] base) {
      final long[] value = base.clone();
      // every listed prime is above 2^253, so a few subtractions reduce a base below 2^256
      while (greaterOrEqual(value, limbs)) {
        subtract(value, limbs);
      }
      if (isZero(value)) {
        return value;
      }
      return fromSigned62(inverse(toSigned62(value)));
    }

    /**
     * value^-1 mod m for 0 < value < m with gcd(value, m) = 1, by Bernstein-Yang divsteps in
     * batches of 62, on five signed 62-bit limbs.
     */
    private long[] inverse(final long[] value) {
      final long[] d = new long[5];
      final long[] e = {1, 0, 0, 0, 0};
      final long[] f = signed62.clone();
      final long[] g = value;
      final long[] t = new long[4];
      int len = 5;
      // eta = -delta, with delta starting at 1
      long eta = -1;
      while (true) {
        eta = divsteps62(eta, f[0], g[0], t);
        updateDe(d, e, t);
        updateFg(len, f, g, t);

        boolean gIsZero = g[0] == 0;
        for (int i = 1; gIsZero && i < len; i++) {
          gIsZero = g[i] == 0;
        }
        if (gIsZero) {
          break;
        }

        // shrink the working length once the top limbs of f and g are only sign extension
        final long fn = f[len - 1];
        final long gn = g[len - 1];
        if (len >= 2 && (fn ^ (fn >> 63)) == 0 && (gn ^ (gn >> 63)) == 0) {
          f[len - 2] |= fn << 62;
          g[len - 2] |= gn << 62;
          len--;
        }
      }
      // g is zero and f is +-1, so d holds +-value^-1
      return normalize(d, f[len - 1]);
    }

    /** [d, e] = t * [d, e] / 2^62 mod m, keeping the limbs in range. */
    private void updateDe(final long[] d, final long[] e, final long[] t) {
      final long u = t[0];
      final long v = t[1];
      final long q = t[2];
      final long r = t[3];
      // add multiples of the modulus so the low 62 bits become zero, starting with corrections for
      // a negative d or e
      final long sd = d[4] >> 63;
      final long se = e[4] >> 63;
      long md = (u & sd) + (v & se);
      long me = (q & sd) + (r & se);

      final Int128 cd = new Int128();
      final Int128 ce = new Int128();
      cd.addProduct(u, d[0]).addProduct(v, e[0]);
      ce.addProduct(q, d[0]).addProduct(r, e[0]);

      md -= (inverse62 * cd.lo + md) & M62;
      me -= (inverse62 * ce.lo + me) & M62;

      cd.addProduct(signed62[0], md).shiftRight62();
      ce.addProduct(signed62[0], me).shiftRight62();

      for (int i = 1; i < 5; i++) {
        cd.addProduct(u, d[i]).addProduct(v, e[i]).addProduct(signed62[i], md);
        ce.addProduct(q, d[i]).addProduct(r, e[i]).addProduct(signed62[i], me);
        d[i - 1] = cd.lo & M62;
        e[i - 1] = ce.lo & M62;
        cd.shiftRight62();
        ce.shiftRight62();
      }
      d[4] = cd.lo;
      e[4] = ce.lo;
    }

    /** Maps r in (-2m, m) to [0, m), negating it first when sign is negative. */
    private long[] normalize(final long[] r, final long sign) {
      long condAdd = r[4] >> 63;
      for (int i = 0; i < 5; i++) {
        r[i] += signed62[i] & condAdd;
      }
      final long condNegate = sign >> 63;
      for (int i = 0; i < 5; i++) {
        r[i] = (r[i] ^ condNegate) - condNegate;
      }
      propagate(r);
      condAdd = r[4] >> 63;
      for (int i = 0; i < 5; i++) {
        r[i] += signed62[i] & condAdd;
      }
      propagate(r);
      return r;
    }
  }

  /**
   * Runs 62 divsteps on the low 62 bits of f and g, writing the transition matrix [u, v, q, r],
   * scaled by 2^62, into t.
   *
   * @return the new eta
   */
  private static long divsteps62(final long etaIn, final long f0, final long g0, final long[] t) {
    long eta = etaIn;
    long u = 1;
    long v = 0;
    long q = 0;
    long r = 1;
    long f = f0;
    long g = g0;
    int i = 62;
    while (true) {
      // count zeros only up to i, with a sentinel bit; each of those divsteps just halves g
      final int zeros = Long.numberOfTrailingZeros(g | (-1L << i));
      g >>>= zeros;
      u <<= zeros;
      v <<= zeros;
      eta -= zeros;
      i -= zeros;
      if (i == 0) {
        break;
      }
      final long w;
      if (eta < 0) {
        // negate eta and replace (f, g) with (g, -f)
        eta = -eta;
        long tmp = f;
        f = g;
        g = -tmp;
        tmp = u;
        u = q;
        q = -tmp;
        tmp = v;
        v = r;
        r = -tmp;
        // cancel up to 6 bits of g, but no more than i, and no more than eta + 1 before eta's
        // sign flips again
        final int limit = (int) Math.min(eta + 1, i);
        final long mask = (-1L >>> (64 - limit)) & 63;
        w = (f * g * (f * f - 2)) & mask;
      } else {
        // cancel up to 4 bits of g
        final int limit = (int) Math.min(eta + 1, i);
        final long mask = (-1L >>> (64 - limit)) & 15;
        final long w0 = f + (((f + 1) & 4) << 1);
        w = (-w0 * g) & mask;
      }
      g += f * w;
      q += u * w;
      r += v * w;
    }
    t[0] = u;
    t[1] = v;
    t[2] = q;
    t[3] = r;
    return eta;
  }

  /** [f, g] = t * [f, g] / 2^62 over the first len limbs. */
  private static void updateFg(final int len, final long[] f, final long[] g, final long[] t) {
    final long u = t[0];
    final long v = t[1];
    final long q = t[2];
    final long r = t[3];
    final Int128 cf = new Int128().addProduct(u, f[0]).addProduct(v, g[0]).shiftRight62();
    final Int128 cg = new Int128().addProduct(q, f[0]).addProduct(r, g[0]).shiftRight62();
    for (int i = 1; i < len; i++) {
      cf.addProduct(u, f[i]).addProduct(v, g[i]);
      cg.addProduct(q, f[i]).addProduct(r, g[i]);
      f[i - 1] = cf.lo & M62;
      g[i - 1] = cg.lo & M62;
      cf.shiftRight62();
      cg.shiftRight62();
    }
    f[len - 1] = cf.lo;
    g[len - 1] = cg.lo;
  }

  private static void propagate(final long[] r) {
    for (int i = 0; i < 4; i++) {
      r[i + 1] += r[i] >> 62;
      r[i] &= M62;
    }
  }

  /** A signed 128-bit accumulator. */
  private static final class Int128 {
    long hi;
    long lo;

    Int128 addProduct(final long a, final long b) {
      final long pLo = a * b;
      final long pHi = Math.multiplyHigh(a, b);
      final long sum = lo + pLo;
      hi += pHi + (Long.compareUnsigned(sum, lo) < 0 ? 1 : 0);
      lo = sum;
      return this;
    }

    Int128 shiftRight62() {
      lo = (lo >>> 62) | (hi << 2);
      hi >>= 62;
      return this;
    }
  }

  private static long inverseMod2To64(final long value) {
    // Newton's iteration doubles the number of correct low bits each step, starting from 3 correct
    // bits for any odd value
    long inverse = value;
    for (int i = 0; i < 5; i++) {
      inverse *= 2 - value * inverse;
    }
    return inverse;
  }

  private static long[] toSigned62(final long[] a) {
    return new long[] {
      a[0] & M62,
      ((a[0] >>> 62) | (a[1] << 2)) & M62,
      ((a[1] >>> 60) | (a[2] << 4)) & M62,
      ((a[2] >>> 58) | (a[3] << 6)) & M62,
      a[3] >>> 56
    };
  }

  private static long[] fromSigned62(final long[] v) {
    return new long[] {
      v[0] | (v[1] << 62),
      (v[1] >>> 2) | (v[2] << 60),
      (v[2] >>> 4) | (v[3] << 58),
      (v[3] >>> 6) | (v[4] << 56)
    };
  }
}
