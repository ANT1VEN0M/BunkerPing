package main

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"math/big"
	"math/bits"
)

// ----- BLAKE2s (RFC 7693) -----

var blake2sIV = [8]uint32{
	0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A,
	0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19,
}

var blake2sSigma = [10][16]uint8{
	{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15},
	{14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3},
	{11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4},
	{7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8},
	{9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13},
	{2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9},
	{12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11},
	{13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10},
	{6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5},
	{10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0},
}

func blake2sG(v *[16]uint32, a, b, c, d int, x, y uint32) {
	v[a] = v[a] + v[b] + x
	v[d] = bits.RotateLeft32(v[d]^v[a], -16)
	v[c] = v[c] + v[d]
	v[b] = bits.RotateLeft32(v[b]^v[c], -12)
	v[a] = v[a] + v[b] + y
	v[d] = bits.RotateLeft32(v[d]^v[a], -8)
	v[c] = v[c] + v[d]
	v[b] = bits.RotateLeft32(v[b]^v[c], -7)
}

func blake2sCompress(h *[8]uint32, block []byte, last bool, t uint64) {
	var m [16]uint32
	for i := 0; i < 16; i++ {
		p := i * 4
		var b0, b1, b2, b3 byte
		if p < len(block) {
			b0 = block[p]
		}
		if p+1 < len(block) {
			b1 = block[p+1]
		}
		if p+2 < len(block) {
			b2 = block[p+2]
		}
		if p+3 < len(block) {
			b3 = block[p+3]
		}
		m[i] = uint32(b0) | uint32(b1)<<8 | uint32(b2)<<16 | uint32(b3)<<24
	}
	var v [16]uint32
	copy(v[:8], h[:])
	copy(v[8:], blake2sIV[:])
	v[12] ^= uint32(t)
	v[13] ^= uint32(t >> 32)
	if last {
		v[14] = ^v[14]
	}
	for r := 0; r < 10; r++ {
		s := &blake2sSigma[r]
		blake2sG(&v, 0, 4, 8, 12, m[s[0]], m[s[1]])
		blake2sG(&v, 1, 5, 9, 13, m[s[2]], m[s[3]])
		blake2sG(&v, 2, 6, 10, 14, m[s[4]], m[s[5]])
		blake2sG(&v, 3, 7, 11, 15, m[s[6]], m[s[7]])
		blake2sG(&v, 0, 5, 10, 15, m[s[8]], m[s[9]])
		blake2sG(&v, 1, 6, 11, 12, m[s[10]], m[s[11]])
		blake2sG(&v, 2, 7, 8, 13, m[s[12]], m[s[13]])
		blake2sG(&v, 3, 4, 9, 14, m[s[14]], m[s[15]])
	}
	for i := 0; i < 8; i++ {
		h[i] ^= v[i] ^ v[i+8]
	}
}

func blake2sSum(input []byte, outLen int, key []byte) []byte {
	if outLen < 1 || outLen > 32 || len(key) > 32 {
		panic("blake2s: invalid parameters")
	}
	h := blake2sIV
	h[0] ^= 0x01010000 ^ uint32(len(key))<<8 ^ uint32(outLen)

	var counter uint64
	offset := 0
	if len(key) > 0 {
		var block [64]byte
		copy(block[:], key)
		if len(input) == 0 {
			blake2sCompress(&h, block[:], true, 64)
			return outputLEWords(h[:], outLen)
		}
		blake2sCompress(&h, block[:], false, 64)
		counter = 64
	}
	for len(input)-offset > 64 {
		blake2sCompress(&h, input[offset:offset+64], false, counter+64)
		offset += 64
		counter += 64
	}
	remaining := len(input) - offset
	var last [64]byte
	copy(last[:], input[offset:])
	blake2sCompress(&h, last[:], true, counter+uint64(remaining))
	return outputLEWords(h[:], outLen)
}

func outputLEWords(h []uint32, outLen int) []byte {
	out := make([]byte, outLen)
	for i := 0; i < outLen; i++ {
		out[i] = byte(h[i/4] >> (8 * uint(i%4)))
	}
	return out
}

// ----- HMAC-BLAKE2s / WireGuard KDF -----

func hmacBlake2s(key, data []byte) []byte {
	k := key
	if len(k) > 64 {
		k = blake2sSum(k, 32, nil)
	}
	var block, ipad, opad [64]byte
	copy(block[:], k)
	for i := 0; i < 64; i++ {
		ipad[i] = block[i] ^ 0x36
		opad[i] = block[i] ^ 0x5c
	}
	inner := append(append([]byte{}, ipad[:]...), data...)
	innerHash := blake2sSum(inner, 32, nil)
	outer := append(append([]byte{}, opad[:]...), innerHash...)
	return blake2sSum(outer, 32, nil)
}

func wgKDF1(key, input []byte) []byte {
	prk := hmacBlake2s(key, input)
	return hmacBlake2s(prk, []byte{1})
}

func wgKDF2(key, input []byte) ([]byte, []byte) {
	prk := hmacBlake2s(key, input)
	t0 := hmacBlake2s(prk, []byte{1})
	t1 := hmacBlake2s(prk, append(append([]byte{}, t0...), 2))
	return t0, t1
}

// ----- X25519 via standard library crypto/ecdh -----

func x25519Public(priv []byte) ([]byte, error) {
	k, err := ecdh.X25519().NewPrivateKey(priv)
	if err != nil {
		return nil, err
	}
	return k.PublicKey().Bytes(), nil
}

func x25519Shared(priv, pub []byte) ([]byte, error) {
	k, err := ecdh.X25519().NewPrivateKey(priv)
	if err != nil {
		return nil, err
	}
	pubKey, err := ecdh.X25519().NewPublicKey(pub)
	if err != nil {
		return nil, err
	}
	return k.ECDH(pubKey)
}

func generateX25519() (priv, pub []byte, err error) {
	k, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		return nil, nil, err
	}
	return k.Bytes(), k.PublicKey().Bytes(), nil
}

// ----- ChaCha20-Poly1305 (RFC 8439) -----

func chachaQuarter(x *[16]uint32, a, b, c, d int) {
	x[a] += x[b]
	x[d] = bits.RotateLeft32(x[d]^x[a], 16)
	x[c] += x[d]
	x[b] = bits.RotateLeft32(x[b]^x[c], 12)
	x[a] += x[b]
	x[d] = bits.RotateLeft32(x[d]^x[a], 8)
	x[c] += x[d]
	x[b] = bits.RotateLeft32(x[b]^x[c], 7)
}

func chachaBlock(key []byte, counter uint32, nonce []byte) [64]byte {
	var state [16]uint32
	state[0] = 0x61707865
	state[1] = 0x3320646E
	state[2] = 0x79622D32
	state[3] = 0x6B206574
	for i := 0; i < 8; i++ {
		state[4+i] = binary.LittleEndian.Uint32(key[i*4:])
	}
	state[12] = counter
	for i := 0; i < 3; i++ {
		state[13+i] = binary.LittleEndian.Uint32(nonce[i*4:])
	}
	x := state
	for r := 0; r < 10; r++ {
		chachaQuarter(&x, 0, 4, 8, 12)
		chachaQuarter(&x, 1, 5, 9, 13)
		chachaQuarter(&x, 2, 6, 10, 14)
		chachaQuarter(&x, 3, 7, 11, 15)
		chachaQuarter(&x, 0, 5, 10, 15)
		chachaQuarter(&x, 1, 6, 11, 12)
		chachaQuarter(&x, 2, 7, 8, 13)
		chachaQuarter(&x, 3, 4, 9, 14)
	}
	var out [64]byte
	for i := 0; i < 16; i++ {
		binary.LittleEndian.PutUint32(out[i*4:], x[i]+state[i])
	}
	return out
}

func chachaXOR(key, nonce []byte, startCounter uint32, input []byte) []byte {
	out := make([]byte, len(input))
	counter := startCounter
	offset := 0
	for offset < len(input) {
		block := chachaBlock(key, counter, nonce)
		take := 64
		if len(input)-offset < take {
			take = len(input) - offset
		}
		for i := 0; i < take; i++ {
			out[offset+i] = input[offset+i] ^ block[i]
		}
		offset += take
		counter++
	}
	return out
}

var poly1305P = new(big.Int).Sub(new(big.Int).Lsh(big.NewInt(1), 130), big.NewInt(5))
var poly1305Mask = new(big.Int).Sub(new(big.Int).Lsh(big.NewInt(1), 128), big.NewInt(1))

func leToBig(b []byte) *big.Int {
	rev := make([]byte, len(b))
	for i := range b {
		rev[len(b)-1-i] = b[i]
	}
	return new(big.Int).SetBytes(rev)
}

func bigToLE(v *big.Int, size int) []byte {
	raw := v.Bytes()
	out := make([]byte, size)
	for i := 0; i < size && i < len(raw); i++ {
		out[i] = raw[len(raw)-1-i]
	}
	return out
}

func poly1305Tag(key, msg []byte) []byte {
	rBytes := make([]byte, 16)
	copy(rBytes, key[:16])
	rBytes[3] &= 15
	rBytes[7] &= 15
	rBytes[11] &= 15
	rBytes[15] &= 15
	rBytes[4] &= 252
	rBytes[8] &= 252
	rBytes[12] &= 252
	r := leToBig(rBytes)
	s := leToBig(key[16:32])
	acc := big.NewInt(0)
	for offset := 0; offset < len(msg); offset += 16 {
		end := offset + 16
		if end > len(msg) {
			end = len(msg)
		}
		chunk := msg[offset:end]
		n := leToBig(chunk)
		n.Add(n, new(big.Int).Lsh(big.NewInt(1), uint(8*len(chunk))))
		acc.Add(acc, n)
		acc.Mul(acc, r)
		acc.Mod(acc, poly1305P)
	}
	acc.Add(acc, s)
	acc.And(acc, poly1305Mask)
	return bigToLE(acc, 16)
}

func chacha20Poly1305Seal(key, nonce, plaintext, aad []byte) []byte {
	if len(key) != 32 || len(nonce) != 12 {
		panic("chacha20poly1305: bad key/nonce size")
	}
	first := chachaBlock(key, 0, nonce)
	polyKey := first[:32]
	ciphertext := make([]byte, len(plaintext))
	if len(plaintext) > 0 {
		copy(ciphertext, chachaXOR(key, nonce, 1, plaintext))
	}
	padAAD := (16 - len(aad)%16) % 16
	padCT := (16 - len(ciphertext)%16) % 16
	macData := make([]byte, 0, len(aad)+padAAD+len(ciphertext)+padCT+16)
	macData = append(macData, aad...)
	macData = append(macData, make([]byte, padAAD)...)
	macData = append(macData, ciphertext...)
	macData = append(macData, make([]byte, padCT)...)
	var lens [16]byte
	binary.LittleEndian.PutUint64(lens[0:8], uint64(len(aad)))
	binary.LittleEndian.PutUint64(lens[8:16], uint64(len(ciphertext)))
	macData = append(macData, lens[:]...)
	tag := poly1305Tag(polyKey, macData)
	return append(ciphertext, tag...)
}

// ----- WireGuard Noise_IKpsk2 handshake initiation -----

const noiseConstruction = "Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s"
const wgIdentifier = "WireGuard v1 zx2c4 Jason@zx2c4.com"
const labelMAC1 = "mac1----"

// buildInitiation constructs a 148-byte WireGuard handshake initiation packet.
func buildInitiation(privateKey, peerPublicKey []byte, senderIndex uint32, epochSeconds int64, nanos int32, ephPrivOverride []byte) ([]byte, error) {
	if len(privateKey) != 32 || len(peerPublicKey) != 32 {
		return nil, errors.New("некорректный размер ключа")
	}
	localPub, err := x25519Public(privateKey)
	if err != nil {
		return nil, err
	}
	ephPriv := ephPrivOverride
	if len(ephPriv) != 32 {
		var pub []byte
		ephPriv, pub, err = generateX25519()
		if err != nil {
			return nil, err
		}
		_ = pub
	}
	ephPub, err := x25519Public(ephPriv)
	if err != nil {
		return nil, err
	}

	chainKey := blake2sSum([]byte(noiseConstruction), 32, nil)
	h := blake2sSum(append(append([]byte{}, chainKey...), []byte(wgIdentifier)...), 32, nil)
	h = blake2sSum(append(append([]byte{}, h...), peerPublicKey...), 32, nil)

	chainKey = wgKDF1(chainKey, ephPub)
	h = blake2sSum(append(append([]byte{}, h...), ephPub...), 32, nil)

	shared, err := x25519Shared(ephPriv, peerPublicKey)
	if err != nil {
		return nil, err
	}
	ck2, k := wgKDF2(chainKey, shared)
	chainKey = ck2
	zeroNonce := make([]byte, 12)
	staticEnc := chacha20Poly1305Seal(k, zeroNonce, localPub, h)
	h = blake2sSum(append(append([]byte{}, h...), staticEnc...), 32, nil)

	shared, err = x25519Shared(privateKey, peerPublicKey)
	if err != nil {
		return nil, err
	}
	_, k = wgKDF2(chainKey, shared)
	tai := uint64(0x400000000000000a) + uint64(epochSeconds)
	var timestamp [12]byte
	binary.BigEndian.PutUint64(timestamp[0:8], tai)
	binary.BigEndian.PutUint32(timestamp[8:12], uint32(nanos))
	tsEnc := chacha20Poly1305Seal(k, zeroNonce, timestamp[:], h)

	out := make([]byte, 148)
	out[0] = 1
	binary.LittleEndian.PutUint32(out[4:8], senderIndex)
	copy(out[8:40], ephPub)
	copy(out[40:88], staticEnc)
	copy(out[88:116], tsEnc)

	mac1Key := blake2sSum(append([]byte(labelMAC1), peerPublicKey...), 32, nil)
	mac1 := blake2sSum(out[:116], 16, mac1Key)
	copy(out[116:132], mac1)
	return out, nil
}

// aesGCMSeal/Open for local storage.
func aesGCMSeal(key, plaintext []byte) ([]byte, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return nil, err
	}
	return gcm.Seal(nonce, nonce, plaintext, nil), nil
}

func aesGCMOpen(key, data []byte) ([]byte, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	if len(data) < gcm.NonceSize() {
		return nil, errors.New("повреждённое хранилище")
	}
	return gcm.Open(nil, data[:gcm.NonceSize()], data[gcm.NonceSize():], nil)
}
