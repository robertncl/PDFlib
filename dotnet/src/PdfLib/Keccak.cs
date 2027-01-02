using System.Buffers.Binary;
using System.Numerics;

namespace PdfLib;

/// <summary>
/// SHA-3, SHAKE128 and SHAKE256 (FIPS 202), which .NET only offers where the operating system does.
/// </summary>
internal sealed class Keccak
{
    private static readonly ulong[] Rounds = MakeRounds();

    private readonly ulong[] _state = new ulong[25];
    private readonly int _rate;
    private readonly int _size;
    private readonly byte _suffix;
    private int _at; // the next byte of the state to take in or give out
    private bool _squeezing;

    /// <summary>The constants of iota, which a shift register makes (3.2.5).</summary>
    private static ulong[] MakeRounds()
    {
        var rounds = new ulong[24];
        int register = 1;
        for (int round = 0; round < 24; round++)
        {
            for (int j = 0; j < 7; j++)
            {
                if ((register & 1) != 0)
                {
                    rounds[round] |= 1UL << ((1 << j) - 1);
                }
                register = (register << 1) ^ ((register >> 7) * 0x171);
            }
        }
        return rounds;
    }

    private Keccak(int rate, int size, byte suffix)
    {
        _rate = rate;
        _size = size;
        _suffix = suffix;
    }

    /// <summary>A digest by its name, or null if it is none of these. Those of SHAKE have the length of RFC 8702, 2.</summary>
    internal static Keccak? Named(string digest) => digest switch
    {
        "SHA3-256" => new Keccak(136, 32, 6),
        "SHA3-384" => new Keccak(104, 48, 6),
        "SHA3-512" => new Keccak(72, 64, 6),
        "SHAKE128" => Shake128(),
        "SHAKE256" => Shake256(),
        _ => null,
    };

    internal static Keccak Shake128() => new(168, 32, 0x1F);

    internal static Keccak Shake256() => new(136, 64, 0x1F);

    /// <summary>The first <paramref name="size"/> bytes that SHAKE256 makes of <paramref name="parts"/>.</summary>
    internal static byte[] Shake256(int size, params byte[][] parts)
    {
        Keccak output = Shake256();
        foreach (byte[] part in parts)
        {
            output.Update(part);
        }
        return output.Squeeze(size);
    }

    internal void Update(ReadOnlySpan<byte> input)
    {
        while (!input.IsEmpty)
        {
            int step = 1;
            if ((_at & 7) == 0 && input.Length >= 8)
            {
                _state[_at >> 3] ^= BinaryPrimitives.ReadUInt64LittleEndian(input);
                step = 8;
            }
            else
            {
                _state[_at >> 3] ^= (ulong)input[0] << (8 * (_at & 7));
            }
            input = input[step..];
            _at += step;
            if (_at == _rate)
            {
                Permute();
                _at = 0;
            }
        }
    }

    /// <summary>The next <paramref name="count"/> bytes; nothing can be taken in after that.</summary>
    internal byte[] Squeeze(int count)
    {
        if (!_squeezing)
        {
            _state[_at >> 3] ^= (ulong)_suffix << (8 * (_at & 7));
            _state[(_rate - 1) >> 3] ^= 0x80UL << 56;
            _squeezing = true;
            _at = _rate;
        }
        var output = new byte[count];
        for (int i = 0; i < count;)
        {
            if (_at == _rate)
            {
                Permute();
                _at = 0;
            }
            int step = 1;
            if ((_at & 7) == 0 && count - i >= 8)
            {
                BinaryPrimitives.WriteUInt64LittleEndian(output.AsSpan(i), _state[_at >> 3]);
                step = 8;
            }
            else
            {
                output[i] = (byte)(_state[_at >> 3] >> (8 * (_at & 7)));
            }
            i += step;
            _at += step;
        }
        return output;
    }

    internal byte[] Digest() => Squeeze(_size);

    /// <summary>KECCAK-f[1600] (3.3), with the steps written out: it is most of the work.</summary>
    private void Permute()
    {
        ulong[] a = _state;
        ulong a0 = a[0], a1 = a[1], a2 = a[2], a3 = a[3], a4 = a[4];
        ulong a5 = a[5], a6 = a[6], a7 = a[7], a8 = a[8], a9 = a[9];
        ulong a10 = a[10], a11 = a[11], a12 = a[12], a13 = a[13], a14 = a[14];
        ulong a15 = a[15], a16 = a[16], a17 = a[17], a18 = a[18], a19 = a[19];
        ulong a20 = a[20], a21 = a[21], a22 = a[22], a23 = a[23], a24 = a[24];
        foreach (ulong constant in Rounds)
        {
            // theta
            ulong c0 = a0 ^ a5 ^ a10 ^ a15 ^ a20;
            ulong c1 = a1 ^ a6 ^ a11 ^ a16 ^ a21;
            ulong c2 = a2 ^ a7 ^ a12 ^ a17 ^ a22;
            ulong c3 = a3 ^ a8 ^ a13 ^ a18 ^ a23;
            ulong c4 = a4 ^ a9 ^ a14 ^ a19 ^ a24;
            ulong d0 = c4 ^ BitOperations.RotateLeft(c1, 1);
            ulong d1 = c0 ^ BitOperations.RotateLeft(c2, 1);
            ulong d2 = c1 ^ BitOperations.RotateLeft(c3, 1);
            ulong d3 = c2 ^ BitOperations.RotateLeft(c4, 1);
            ulong d4 = c3 ^ BitOperations.RotateLeft(c0, 1);
            // rho and pi
            ulong b0 = a0 ^ d0;
            ulong b1 = BitOperations.RotateLeft(a6 ^ d1, 44);
            ulong b2 = BitOperations.RotateLeft(a12 ^ d2, 43);
            ulong b3 = BitOperations.RotateLeft(a18 ^ d3, 21);
            ulong b4 = BitOperations.RotateLeft(a24 ^ d4, 14);
            ulong b5 = BitOperations.RotateLeft(a3 ^ d3, 28);
            ulong b6 = BitOperations.RotateLeft(a9 ^ d4, 20);
            ulong b7 = BitOperations.RotateLeft(a10 ^ d0, 3);
            ulong b8 = BitOperations.RotateLeft(a16 ^ d1, 45);
            ulong b9 = BitOperations.RotateLeft(a22 ^ d2, 61);
            ulong b10 = BitOperations.RotateLeft(a1 ^ d1, 1);
            ulong b11 = BitOperations.RotateLeft(a7 ^ d2, 6);
            ulong b12 = BitOperations.RotateLeft(a13 ^ d3, 25);
            ulong b13 = BitOperations.RotateLeft(a19 ^ d4, 8);
            ulong b14 = BitOperations.RotateLeft(a20 ^ d0, 18);
            ulong b15 = BitOperations.RotateLeft(a4 ^ d4, 27);
            ulong b16 = BitOperations.RotateLeft(a5 ^ d0, 36);
            ulong b17 = BitOperations.RotateLeft(a11 ^ d1, 10);
            ulong b18 = BitOperations.RotateLeft(a17 ^ d2, 15);
            ulong b19 = BitOperations.RotateLeft(a23 ^ d3, 56);
            ulong b20 = BitOperations.RotateLeft(a2 ^ d2, 62);
            ulong b21 = BitOperations.RotateLeft(a8 ^ d3, 55);
            ulong b22 = BitOperations.RotateLeft(a14 ^ d4, 39);
            ulong b23 = BitOperations.RotateLeft(a15 ^ d0, 41);
            ulong b24 = BitOperations.RotateLeft(a21 ^ d1, 2);
            // chi
            a0 = b0 ^ (~b1 & b2);
            a1 = b1 ^ (~b2 & b3);
            a2 = b2 ^ (~b3 & b4);
            a3 = b3 ^ (~b4 & b0);
            a4 = b4 ^ (~b0 & b1);
            a5 = b5 ^ (~b6 & b7);
            a6 = b6 ^ (~b7 & b8);
            a7 = b7 ^ (~b8 & b9);
            a8 = b8 ^ (~b9 & b5);
            a9 = b9 ^ (~b5 & b6);
            a10 = b10 ^ (~b11 & b12);
            a11 = b11 ^ (~b12 & b13);
            a12 = b12 ^ (~b13 & b14);
            a13 = b13 ^ (~b14 & b10);
            a14 = b14 ^ (~b10 & b11);
            a15 = b15 ^ (~b16 & b17);
            a16 = b16 ^ (~b17 & b18);
            a17 = b17 ^ (~b18 & b19);
            a18 = b18 ^ (~b19 & b15);
            a19 = b19 ^ (~b15 & b16);
            a20 = b20 ^ (~b21 & b22);
            a21 = b21 ^ (~b22 & b23);
            a22 = b22 ^ (~b23 & b24);
            a23 = b23 ^ (~b24 & b20);
            a24 = b24 ^ (~b20 & b21);
            a0 ^= constant; // iota
        }
        a[0] = a0;
        a[1] = a1;
        a[2] = a2;
        a[3] = a3;
        a[4] = a4;
        a[5] = a5;
        a[6] = a6;
        a[7] = a7;
        a[8] = a8;
        a[9] = a9;
        a[10] = a10;
        a[11] = a11;
        a[12] = a12;
        a[13] = a13;
        a[14] = a14;
        a[15] = a15;
        a[16] = a16;
        a[17] = a17;
        a[18] = a18;
        a[19] = a19;
        a[20] = a20;
        a[21] = a21;
        a[22] = a22;
        a[23] = a23;
        a[24] = a24;
    }
}
