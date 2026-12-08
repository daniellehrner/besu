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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.apache.tuweni.bytes.Bytes;
import org.junit.jupiter.api.Test;

class KnownPrimeInversionTest {

  // listed here independently of KnownPrimeInversion
  private static final List<BigInteger> PRIMES =
      List.of(
          hex("30644e72e131a029b85045b68181585d2833e84879b9709143e1f593f0000001"),
          hex("30644e72e131a029b85045b68181585d97816a916871ca8d3c208c16d87cfd47"),
          hex("fffffffffffffffffffffffffffffffffffffffffffffffffffffffefffffc2f"),
          hex("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141"),
          hex("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff"),
          hex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"),
          hex("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001"));

  private static final BigInteger TWO_256 = BigInteger.ONE.shiftLeft(256);

  private final Random random = new Random(0x6d6f64657870L);

  @Test
  void listedModuliArePrime() {
    for (final BigInteger p : PRIMES) {
      assertThat(p.isProbablePrime(128)).isTrue();
    }
  }

  @Test
  void invertsModuloEachKnownPrime() {
    for (final BigInteger p : PRIMES) {
      for (int i = 0; i < 500; i++) {
        checkInverted(new BigInteger(256, random), p);
        checkInverted(new BigInteger(1 + random.nextInt(255), random), p);
      }
      checkInverted(BigInteger.ZERO, p);
      checkInverted(BigInteger.ONE, p);
      checkInverted(BigInteger.TWO, p);
      checkInverted(p.subtract(BigInteger.ONE), p);
      checkInverted(TWO_256.subtract(BigInteger.ONE), p);
      // multiples of p below 2^256, and their neighbours
      for (BigInteger k = p; k.compareTo(TWO_256) < 0; k = k.add(p)) {
        checkInverted(k, p);
        checkInverted(k.subtract(BigInteger.ONE), p);
        if (k.add(BigInteger.ONE).compareTo(TWO_256) < 0) {
          checkInverted(k.add(BigInteger.ONE), p);
        }
      }
    }
  }

  @Test
  void readsZeroPaddedOperands() {
    for (final BigInteger p : PRIMES) {
      for (int i = 0; i < 50; i++) {
        final BigInteger base = new BigInteger(256, random);
        final int baseLength = 32 + random.nextInt(40);
        final int exponentLength = 32 + random.nextInt(40);
        final int modulusLength = 32 + random.nextInt(40);
        final byte[] input =
            input(base, p.subtract(BigInteger.TWO), p, baseLength, exponentLength, modulusLength);
        assertThat(
                KnownPrimeInversion.invertModuloKnownPrime(
                    input, baseLength, exponentLength, modulusLength))
            .isEqualTo(expected(base, p.subtract(BigInteger.TWO), p, modulusLength));
      }
    }
  }

  @Test
  void anInputEndingInsideTheModulusNamesAnotherModulus() {
    // the missing low bytes of the modulus are zeros, so it is no longer the prime
    final BigInteger p = PRIMES.get(0);
    final byte[] input = input(BigInteger.TEN, p.subtract(BigInteger.TWO), p, 32, 32, 32);
    final byte[] truncated = Arrays.copyOf(input, input.length - 1);
    assertThat(KnownPrimeInversion.invertModuloKnownPrime(truncated, 32, 32, 32)).isNull();
  }

  @Test
  void declinesAnythingButAKnownPrimeInversion() {
    for (final BigInteger p : PRIMES) {
      final BigInteger inversion = p.subtract(BigInteger.TWO);
      final BigInteger base = new BigInteger(256, random);
      assertThat(compute(base, p.subtract(BigInteger.ONE), p)).isNull();
      assertThat(compute(base, p.subtract(BigInteger.valueOf(3)), p)).isNull();
      assertThat(compute(base, inversion.flipBit(random.nextInt(256)), p)).isNull();
      assertThat(compute(base, inversion.add(TWO_256), p)).isNull();
      assertThat(compute(base, p.add(BigInteger.ONE).shiftRight(2), p)).isNull();
      assertThat(compute(base, inversion, p.add(BigInteger.TWO))).isNull();
      assertThat(compute(base, inversion, p.add(TWO_256))).isNull();
      // a base above 256 bits
      assertThat(compute(TWO_256.add(base), inversion, p)).isNull();
    }
    final BigInteger odd = new BigInteger(256, random).setBit(0);
    assertThat(compute(BigInteger.TWO, odd.subtract(BigInteger.TWO), odd)).isNull();
    assertThat(compute(BigInteger.TWO, BigInteger.TWO, BigInteger.ZERO)).isNull();
    assertThat(
            KnownPrimeInversion.invertModuloKnownPrime(
                input(BigInteger.TWO, BigInteger.TWO, BigInteger.ZERO, 1, 1, 0), 1, 1, 0))
        .isNull();
  }

  @Test
  void agreesWithThePrecompile() {
    final BigIntegerModularExponentiationPrecompiledContract contract =
        new BigIntegerModularExponentiationPrecompiledContract(null, 1024L);
    for (final BigInteger p : PRIMES) {
      for (int i = 0; i < 20; i++) {
        final BigInteger base = new BigInteger(256, random);
        final byte[] input = input(base, p.subtract(BigInteger.TWO), p, 32, 32, 32);
        assertThat(contract.computePrecompile(Bytes.wrap(input), null).output().toArrayUnsafe())
            .isEqualTo(expected(base, p.subtract(BigInteger.TWO), p, 32));
      }
    }
  }

  private void checkInverted(final BigInteger base, final BigInteger p) {
    final BigInteger exponent = p.subtract(BigInteger.TWO);
    final int baseLength = Math.max(1, (base.bitLength() + 7) / 8);
    final byte[] input = input(base, exponent, p, baseLength, 32, 32);
    assertThat(KnownPrimeInversion.invertModuloKnownPrime(input, baseLength, 32, 32))
        .as("%s^-1 mod %s", base.toString(16), p.toString(16))
        .isEqualTo(expected(base, exponent, p, 32));
  }

  private static byte[] compute(
      final BigInteger base, final BigInteger exponent, final BigInteger modulus) {
    final int baseLength = Math.max(1, (base.bitLength() + 7) / 8);
    final int exponentLength = Math.max(1, (exponent.bitLength() + 7) / 8);
    final int modulusLength = Math.max(1, (modulus.bitLength() + 7) / 8);
    return KnownPrimeInversion.invertModuloKnownPrime(
        input(base, exponent, modulus, baseLength, exponentLength, modulusLength),
        baseLength,
        exponentLength,
        modulusLength);
  }

  private static byte[] expected(
      final BigInteger base,
      final BigInteger exponent,
      final BigInteger modulus,
      final int modulusLength) {
    return fixed(base.modPow(exponent, modulus), modulusLength);
  }

  private static byte[] input(
      final BigInteger base,
      final BigInteger exponent,
      final BigInteger modulus,
      final int baseLength,
      final int exponentLength,
      final int modulusLength) {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(fixed(BigInteger.valueOf(baseLength), 32));
    out.writeBytes(fixed(BigInteger.valueOf(exponentLength), 32));
    out.writeBytes(fixed(BigInteger.valueOf(modulusLength), 32));
    out.writeBytes(fixed(base, baseLength));
    out.writeBytes(fixed(exponent, exponentLength));
    out.writeBytes(fixed(modulus, modulusLength));
    return out.toByteArray();
  }

  private static byte[] fixed(final BigInteger value, final int length) {
    final byte[] bytes = value.toByteArray();
    final byte[] out = new byte[length];
    final int n = Math.min(length, bytes.length);
    System.arraycopy(bytes, bytes.length - n, out, length - n, n);
    return out;
  }

  private static BigInteger hex(final String hex) {
    return new BigInteger(hex, 16);
  }
}
