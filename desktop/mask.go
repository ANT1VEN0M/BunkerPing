package main

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"math/big"
	"strings"
)

var ruSNIList = []string{
	"yandex.ru", "ya.ru", "vk.com", "ozon.ru", "mail.ru", "rutube.ru",
	"wildberries.ru", "avito.ru", "gosuslugi.ru", "dzen.ru", "sberbank.ru",
}

var quicInitialSaltV1, _ = hex.DecodeString("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")

const (
	minQuicDatagram = 1200
	quicPNLength    = 4
	quicTagLength   = 16
)

func cryptoRandBytes(n int) []byte {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return b
}

func cryptoRandInt(n int) int {
	if n <= 0 {
		return 0
	}
	v, err := rand.Int(rand.Reader, big.NewInt(int64(n)))
	if err != nil {
		panic(err)
	}
	return int(v.Int64())
}

func randomRUSNI() string {
	return ruSNIList[cryptoRandInt(len(ruSNIList))]
}

// randomRUQuicI1 returns an AmneziaWG I1 spec containing a QUIC v1 Initial
// packet with a Russian SNI, matching the Android client.
func randomRUQuicI1() string {
	pkt := quicInitial(randomRUSNI())
	return "<b 0x" + hex.EncodeToString(pkt) + ">"
}

func hmacSHA256(key, data []byte) []byte {
	m := hmac.New(sha256.New, key)
	m.Write(data)
	return m.Sum(nil)
}

func quicExpandLabel(secret []byte, label string, length int) []byte {
	fullLabel := []byte("tls13 " + label)
	info := make([]byte, 0, 4+1+len(fullLabel)+1)
	var l [2]byte
	binary.BigEndian.PutUint16(l[:], uint16(length))
	info = append(info, l[:]...)
	info = append(info, byte(len(fullLabel)))
	info = append(info, fullLabel...)
	info = append(info, 0)
	info = append(info, 1)
	return hmacSHA256(secret, info)[:length]
}

func quicVarint(v uint64, forceLength int) []byte {
	length := forceLength
	if length == 0 {
		switch {
		case v < 0x40:
			length = 1
		case v < 0x4000:
			length = 2
		case v < 0x40000000:
			length = 4
		default:
			length = 8
		}
	}
	var prefix byte
	switch length {
	case 1:
		prefix = 0x00
	case 2:
		prefix = 0x40
	case 4:
		prefix = 0x80
	default:
		prefix = 0xC0
	}
	out := make([]byte, length)
	for i := 0; i < length; i++ {
		out[i] = byte(v >> uint(8*(length-1-i)))
	}
	out[0] |= prefix
	return out
}

func appendU16(b []byte, v int) []byte {
	return append(b, byte(v>>8), byte(v))
}

func quicTransportParameters() []byte {
	var out []byte
	param := func(id uint64, value uint64) {
		val := quicVarint(value, 0)
		out = append(out, quicVarint(id, 0)...)
		out = append(out, quicVarint(uint64(len(val)), 0)...)
		out = append(out, val...)
	}
	param(0x01, 30_000)
	param(0x03, 1472)
	param(0x04, 15_728_640)
	param(0x05, 6_291_456)
	param(0x06, 6_291_456)
	param(0x07, 6_291_456)
	param(0x08, 100)
	param(0x09, 103)
	out = append(out, quicVarint(0x0f, 0)...)
	out = append(out, quicVarint(0, 0)...)
	return out
}

func quicClientHello(sni string) []byte {
	var ext bytes.Buffer
	addExt := func(typ int, body []byte) {
		var hdr [4]byte
		binary.BigEndian.PutUint16(hdr[0:2], uint16(typ))
		binary.BigEndian.PutUint16(hdr[2:4], uint16(len(body)))
		ext.Write(hdr[:])
		ext.Write(body)
	}

	name := []byte(sni)
	var sniBody []byte
	sniBody = appendU16(sniBody, len(name)+3)
	sniBody = append(sniBody, 0)
	sniBody = appendU16(sniBody, len(name))
	sniBody = append(sniBody, name...)
	addExt(0x0000, sniBody)

	var groups []byte
	groups = appendU16(groups, 6)
	groups = appendU16(groups, 0x001d)
	groups = appendU16(groups, 0x0017)
	groups = appendU16(groups, 0x0018)
	addExt(0x000a, groups)

	sigAlgs := []int{0x0403, 0x0804, 0x0401, 0x0503, 0x0805, 0x0501, 0x0806, 0x0601}
	var sigBody []byte
	sigBody = appendU16(sigBody, len(sigAlgs)*2)
	for _, a := range sigAlgs {
		sigBody = appendU16(sigBody, a)
	}
	addExt(0x000d, sigBody)

	var alpn []byte
	alpn = appendU16(alpn, 3)
	alpn = append(alpn, 2)
	alpn = append(alpn, []byte("h3")...)
	addExt(0x0010, alpn)

	addExt(0x002b, []byte{2, 0x03, 0x04})
	addExt(0x002d, []byte{1, 1})

	var share []byte
	share = appendU16(share, 36)
	share = appendU16(share, 0x001d)
	share = appendU16(share, 32)
	share = append(share, cryptoRandBytes(32)...)
	addExt(0x0033, share)
	addExt(0x0039, quicTransportParameters())

	var body []byte
	body = appendU16(body, 0x0303)
	body = append(body, cryptoRandBytes(32)...)
	body = append(body, 0)
	body = appendU16(body, 6)
	body = appendU16(body, 0x1301)
	body = appendU16(body, 0x1302)
	body = appendU16(body, 0x1303)
	body = append(body, 1, 0)
	body = appendU16(body, ext.Len())
	body = append(body, ext.Bytes()...)

	out := make([]byte, 0, 4+len(body))
	out = append(out, 1)
	out = append(out, byte(len(body)>>16), byte(len(body)>>8), byte(len(body)))
	out = append(out, body...)
	return out
}

func quicCryptoFrame(data []byte) []byte {
	var out []byte
	out = append(out, 0x06)
	out = append(out, quicVarint(0, 0)...)
	out = append(out, quicVarint(uint64(len(data)), 0)...)
	out = append(out, data...)
	return out
}

func quicInitial(sni string) []byte {
	dcid := cryptoRandBytes(8)
	initialSecret := hmacSHA256(quicInitialSaltV1, dcid)
	clientSecret := quicExpandLabel(initialSecret, "client in", 32)
	key := quicExpandLabel(clientSecret, "quic key", 16)
	iv := quicExpandLabel(clientSecret, "quic iv", 12)
	hp := quicExpandLabel(clientSecret, "quic hp", 16)

	cryptoData := quicCryptoFrame(quicClientHello(sni))
	var headerWithoutLength []byte
	headerWithoutLength = append(headerWithoutLength, byte(0xC0|(quicPNLength-1)))
	headerWithoutLength = append(headerWithoutLength, 0, 0, 0, 1)
	headerWithoutLength = append(headerWithoutLength, byte(len(dcid)))
	headerWithoutLength = append(headerWithoutLength, dcid...)
	headerWithoutLength = append(headerWithoutLength, 0, 0)

	payloadLength := minQuicDatagram - len(headerWithoutLength) - 2 - quicPNLength - quicTagLength
	if payloadLength < len(cryptoData) {
		// Should never happen with our fixed ClientHello.
		payloadLength = len(cryptoData)
	}
	payload := make([]byte, payloadLength)
	copy(payload, cryptoData)

	header := make([]byte, 0, len(headerWithoutLength)+2+quicPNLength)
	header = append(header, headerWithoutLength...)
	header = append(header, quicVarint(uint64(quicPNLength+len(payload)+quicTagLength), 2)...)
	header = append(header, 0, 0, 0, 0) // PN = 0

	nonce := make([]byte, len(iv))
	copy(nonce, iv)
	for i := 0; i < quicPNLength; i++ {
		nonce[len(nonce)-quicPNLength+i] ^= header[len(header)-quicPNLength+i]
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		panic(err)
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		panic(err)
	}
	ciphertext := gcm.Seal(nil, nonce, payload, header)

	sample := ciphertext[4-quicPNLength : 4-quicPNLength+16]
	hpBlock, err := aes.NewCipher(hp)
	if err != nil {
		panic(err)
	}
	var mask [16]byte
	hpBlock.Encrypt(mask[:], sample)
	header[0] ^= mask[0] & 0x0f
	pnOffset := len(header) - quicPNLength
	for i := 0; i < quicPNLength; i++ {
		header[pnOffset+i] ^= mask[1+i]
	}
	return append(header, ciphertext...)
}

// parseObfSpec parses AmneziaWG I1..I5 specs like "<b 0x...><r 32>".
func parseObfSpec(spec string) []byte {
	var out []byte
	rest := spec
	for {
		start := strings.IndexByte(rest, '<')
		if start < 0 {
			break
		}
		end := strings.IndexByte(rest[start:], '>')
		if end < 0 {
			break
		}
		inner := rest[start+1 : start+end]
		rest = rest[start+end+1:]
		fields := strings.Fields(inner)
		if len(fields) == 0 {
			continue
		}
		tag := strings.ToLower(fields[0])
		arg := ""
		if len(fields) > 1 {
			arg = strings.Join(fields[1:], " ")
		}
		switch tag {
		case "b":
			h := strings.TrimPrefix(strings.TrimPrefix(arg, "0x"), "0X")
			var clean strings.Builder
			for _, r := range h {
				if (r >= '0' && r <= '9') || (r >= 'a' && r <= 'f') || (r >= 'A' && r <= 'F') {
					clean.WriteRune(r)
				}
			}
			if clean.Len()%2 != 0 {
				continue
			}
			if data, err := hex.DecodeString(clean.String()); err == nil {
				out = append(out, data...)
			}
		case "r":
			n := 0
			fmt.Sscanf(arg, "%d", &n)
			if n > 0 {
				if n > 1200 {
					n = 1200
				}
				out = append(out, cryptoRandBytes(n)...)
			}
		case "rc", "rd":
			n := 0
			fmt.Sscanf(arg, "%d", &n)
			if n > 0 {
				if n > 1200 {
					n = 1200
				}
				const chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
				buf := make([]byte, n)
				for i := range buf {
					if tag == "rd" {
						buf[i] = byte('0' + cryptoRandInt(10))
					} else {
						buf[i] = chars[cryptoRandInt(len(chars))]
					}
				}
				out = append(out, buf...)
			}
		}
	}
	return out
}

// buildObfuscationPackets returns I1..I5 and Jc junk packets for AmneziaWG.
func buildObfuscationPackets(iface map[string]string) [][]byte {
	var out [][]byte
	for _, key := range []string{"i1", "i2", "i3", "i4", "i5"} {
		spec := strings.TrimSpace(iface[key])
		if spec == "" {
			continue
		}
		if data := parseObfSpec(spec); len(data) > 0 {
			out = append(out, data)
		}
	}
	count := atoiDefault(iface["jc"], 0)
	if count < 0 {
		count = 0
	}
	if count > 16 {
		count = 16
	}
	minSize := atoiDefault(iface["jmin"], 40)
	if minSize < 0 {
		minSize = 0
	}
	maxSize := atoiDefault(iface["jmax"], 70)
	if maxSize < minSize {
		maxSize = minSize
	}
	for i := 0; i < count; i++ {
		size := minSize
		if maxSize > minSize {
			size = minSize + cryptoRandInt(maxSize-minSize)
		}
		if size < 1 {
			size = 1
		}
		if size > 1200 {
			size = 1200
		}
		out = append(out, cryptoRandBytes(size))
	}
	return out
}
