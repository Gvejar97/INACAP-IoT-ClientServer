// ============================================================================
//  cripto_iot.h  -  Cifrado de tramas compatible con CryptoUtil.kt de las apps
//
//  Formato de cada línea:  base64(IV) : base64(TEXTO_CIFRADO) : base64(HMAC)
//    - AES-128 modo CBC, padding PKCS#7, IV aleatorio de 16 bytes por mensaje
//    - HMAC-SHA256 sobre (IV + texto cifrado) para integridad/autenticidad
//
//  Implementación propia y autocontenida (no requiere instalar librerías).
//  Las claves DEBEN ser idénticas a las de CryptoUtil.kt.
// ============================================================================
#pragma once
#include <stdint.h>
#include <string.h>
#include <stddef.h>

namespace cripto {

// ---------------------------------------------------------------- claves (PSK)
static const uint8_t CLAVE_AES[16] = {
  'I','o','T','-','I','n','a','c','a','p','-','A','E','S','1','6'
};
static const char CLAVE_HMAC[] = "IoT-Inacap-HMAC-Integridad-2026!";

// ---------------------------------------------------------------- AES-128
static uint8_t SBOX[256];
static uint8_t RSBOX[256];
static uint8_t RONDAS[176];
static bool listo = false;

static inline uint8_t rotl8(uint8_t x, int s) { return (uint8_t)((x << s) | (x >> (8 - s))); }
static inline uint8_t xtime(uint8_t x) { return (uint8_t)((x << 1) ^ ((x & 0x80) ? 0x1B : 0x00)); }
static uint8_t gmul(uint8_t a, uint8_t b) {
  uint8_t p = 0;
  while (b) { if (b & 1) p ^= a; a = xtime(a); b >>= 1; }
  return p;
}

// La S-box se calcula al iniciar (evita errores de tipeo en tablas de 256 valores)
static void generarSbox() {
  uint8_t p = 1, q = 1;
  do {
    p = (uint8_t)(p ^ (uint8_t)(p << 1) ^ ((p & 0x80) ? 0x1B : 0));
    q ^= (uint8_t)(q << 1);
    q ^= (uint8_t)(q << 2);
    q ^= (uint8_t)(q << 4);
    if (q & 0x80) q ^= 0x09;
    uint8_t x = (uint8_t)(q ^ rotl8(q, 1) ^ rotl8(q, 2) ^ rotl8(q, 3) ^ rotl8(q, 4));
    SBOX[p] = (uint8_t)(x ^ 0x63);
  } while (p != 1);
  SBOX[0] = 0x63;
  for (int i = 0; i < 256; i++) RSBOX[SBOX[i]] = (uint8_t)i;
}

static void expandirClave() {
  static const uint8_t RCON[11] = {0x8d,0x01,0x02,0x04,0x08,0x10,0x20,0x40,0x80,0x1b,0x36};
  memcpy(RONDAS, CLAVE_AES, 16);
  for (int i = 16; i < 176; i += 4) {
    uint8_t t[4] = { RONDAS[i-4], RONDAS[i-3], RONDAS[i-2], RONDAS[i-1] };
    if (i % 16 == 0) {
      uint8_t tmp = t[0];
      t[0] = (uint8_t)(SBOX[t[1]] ^ RCON[i / 16]);
      t[1] = SBOX[t[2]];
      t[2] = SBOX[t[3]];
      t[3] = SBOX[tmp];
    }
    for (int j = 0; j < 4; j++) RONDAS[i + j] = (uint8_t)(RONDAS[i - 16 + j] ^ t[j]);
  }
}

static void iniciar() {
  if (listo) return;
  generarSbox();
  expandirClave();
  listo = true;
}

static void sumarClave(uint8_t* s, int ronda) { for (int i = 0; i < 16; i++) s[i] ^= RONDAS[ronda * 16 + i]; }

static void desplazarFilas(uint8_t* s, bool inversa) {
  uint8_t t[16];
  for (int c = 0; c < 4; c++)
    for (int r = 0; r < 4; r++) {
      int origen = inversa ? ((c - r + 4) % 4) : ((c + r) % 4);
      t[c * 4 + r] = s[origen * 4 + r];
    }
  memcpy(s, t, 16);
}

static void mezclarColumnas(uint8_t* s, bool inversa) {
  for (int c = 0; c < 4; c++) {
    uint8_t* a = s + c * 4;
    uint8_t a0 = a[0], a1 = a[1], a2 = a[2], a3 = a[3];
    if (!inversa) {
      a[0] = (uint8_t)(gmul(a0,2) ^ gmul(a1,3) ^ a2 ^ a3);
      a[1] = (uint8_t)(a0 ^ gmul(a1,2) ^ gmul(a2,3) ^ a3);
      a[2] = (uint8_t)(a0 ^ a1 ^ gmul(a2,2) ^ gmul(a3,3));
      a[3] = (uint8_t)(gmul(a0,3) ^ a1 ^ a2 ^ gmul(a3,2));
    } else {
      a[0] = (uint8_t)(gmul(a0,14) ^ gmul(a1,11) ^ gmul(a2,13) ^ gmul(a3,9));
      a[1] = (uint8_t)(gmul(a0,9)  ^ gmul(a1,14) ^ gmul(a2,11) ^ gmul(a3,13));
      a[2] = (uint8_t)(gmul(a0,13) ^ gmul(a1,9)  ^ gmul(a2,14) ^ gmul(a3,11));
      a[3] = (uint8_t)(gmul(a0,11) ^ gmul(a1,13) ^ gmul(a2,9)  ^ gmul(a3,14));
    }
  }
}

static void cifrarBloque(uint8_t* s) {
  sumarClave(s, 0);
  for (int ronda = 1; ronda <= 10; ronda++) {
    for (int i = 0; i < 16; i++) s[i] = SBOX[s[i]];
    desplazarFilas(s, false);
    if (ronda != 10) mezclarColumnas(s, false);
    sumarClave(s, ronda);
  }
}

static void descifrarBloque(uint8_t* s) {
  sumarClave(s, 10);
  for (int ronda = 9; ronda >= 0; ronda--) {
    desplazarFilas(s, true);
    for (int i = 0; i < 16; i++) s[i] = RSBOX[s[i]];
    sumarClave(s, ronda);
    if (ronda != 0) mezclarColumnas(s, true);
  }
}

// ---------------------------------------------------------------- SHA-256 / HMAC
struct Sha256 {
  uint32_t h[8];
  uint8_t buf[64];
  uint64_t largo;
  size_t usado;
};

static const uint32_t K256[64] = {
  0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
  0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
  0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
  0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
  0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
  0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
  0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
  0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
};

static inline uint32_t ror32(uint32_t x, int n) { return (x >> n) | (x << (32 - n)); }

static void shaBloque(Sha256& c, const uint8_t* d) {
  uint32_t w[64];
  for (int i = 0; i < 16; i++)
    w[i] = ((uint32_t)d[i*4] << 24) | ((uint32_t)d[i*4+1] << 16) | ((uint32_t)d[i*4+2] << 8) | d[i*4+3];
  for (int i = 16; i < 64; i++) {
    uint32_t s0 = ror32(w[i-15], 7) ^ ror32(w[i-15], 18) ^ (w[i-15] >> 3);
    uint32_t s1 = ror32(w[i-2], 17) ^ ror32(w[i-2], 19) ^ (w[i-2] >> 10);
    w[i] = w[i-16] + s0 + w[i-7] + s1;
  }
  uint32_t a=c.h[0],b=c.h[1],cc=c.h[2],dd=c.h[3],e=c.h[4],f=c.h[5],g=c.h[6],h=c.h[7];
  for (int i = 0; i < 64; i++) {
    uint32_t S1 = ror32(e,6) ^ ror32(e,11) ^ ror32(e,25);
    uint32_t ch = (e & f) ^ (~e & g);
    uint32_t t1 = h + S1 + ch + K256[i] + w[i];
    uint32_t S0 = ror32(a,2) ^ ror32(a,13) ^ ror32(a,22);
    uint32_t mj = (a & b) ^ (a & cc) ^ (b & cc);
    uint32_t t2 = S0 + mj;
    h = g; g = f; f = e; e = dd + t1; dd = cc; cc = b; b = a; a = t1 + t2;
  }
  c.h[0]+=a; c.h[1]+=b; c.h[2]+=cc; c.h[3]+=dd; c.h[4]+=e; c.h[5]+=f; c.h[6]+=g; c.h[7]+=h;
}

static void shaIniciar(Sha256& c) {
  static const uint32_t H0[8] = {0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19};
  memcpy(c.h, H0, sizeof(H0));
  c.largo = 0; c.usado = 0;
}

static void shaAgregar(Sha256& c, const uint8_t* d, size_t n) {
  for (size_t i = 0; i < n; i++) {
    c.buf[c.usado++] = d[i];
    if (c.usado == 64) { shaBloque(c, c.buf); c.usado = 0; }
  }
  c.largo += (uint64_t)n * 8;
}

static void shaFinal(Sha256& c, uint8_t out[32]) {
  uint64_t bits = c.largo;
  uint8_t uno = 0x80, cero = 0;
  shaAgregar(c, &uno, 1);
  while (c.usado != 56) shaAgregar(c, &cero, 1);
  uint8_t lb[8];
  for (int i = 0; i < 8; i++) lb[i] = (uint8_t)(bits >> (56 - 8 * i));
  shaAgregar(c, lb, 8);
  for (int i = 0; i < 8; i++) {
    out[i*4]   = (uint8_t)(c.h[i] >> 24);
    out[i*4+1] = (uint8_t)(c.h[i] >> 16);
    out[i*4+2] = (uint8_t)(c.h[i] >> 8);
    out[i*4+3] = (uint8_t)(c.h[i]);
  }
}

// HMAC-SHA256(clave, a || b)
static void hmac(const uint8_t* a, size_t na, const uint8_t* b, size_t nb, uint8_t out[32]) {
  uint8_t k[64];
  memset(k, 0, 64);
  memcpy(k, CLAVE_HMAC, strlen(CLAVE_HMAC));   // la clave mide < 64 bytes
  uint8_t ipad[64], opad[64];
  for (int i = 0; i < 64; i++) { ipad[i] = k[i] ^ 0x36; opad[i] = k[i] ^ 0x5c; }
  Sha256 c; uint8_t interno[32];
  shaIniciar(c); shaAgregar(c, ipad, 64); shaAgregar(c, a, na); shaAgregar(c, b, nb); shaFinal(c, interno);
  shaIniciar(c); shaAgregar(c, opad, 64); shaAgregar(c, interno, 32); shaFinal(c, out);
}

// ---------------------------------------------------------------- Base64
static const char B64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

static size_t b64Codificar(const uint8_t* in, size_t n, char* out) {
  size_t o = 0;
  for (size_t i = 0; i < n; i += 3) {
    uint32_t v = (uint32_t)in[i] << 16;
    if (i + 1 < n) v |= (uint32_t)in[i+1] << 8;
    if (i + 2 < n) v |= in[i+2];
    out[o++] = B64[(v >> 18) & 63];
    out[o++] = B64[(v >> 12) & 63];
    out[o++] = (i + 1 < n) ? B64[(v >> 6) & 63] : '=';
    out[o++] = (i + 2 < n) ? B64[v & 63] : '=';
  }
  out[o] = 0;
  return o;
}

static int b64Valor(char c) {
  if (c >= 'A' && c <= 'Z') return c - 'A';
  if (c >= 'a' && c <= 'z') return c - 'a' + 26;
  if (c >= '0' && c <= '9') return c - '0' + 52;
  if (c == '+') return 62;
  if (c == '/') return 63;
  return -1;
}

// Devuelve bytes decodificados, o -1 si el texto no es Base64 válido
static int b64Decodificar(const char* in, size_t n, uint8_t* out, size_t maxOut) {
  uint32_t acc = 0; int bits = 0; size_t o = 0;
  for (size_t i = 0; i < n; i++) {
    if (in[i] == '=') break;
    int v = b64Valor(in[i]);
    if (v < 0) return -1;
    acc = (acc << 6) | (uint32_t)v; bits += 6;
    if (bits >= 8) {
      bits -= 8;
      if (o >= maxOut) return -1;
      out[o++] = (uint8_t)(acc >> bits);
    }
  }
  return (int)o;
}

// ---------------------------------------------------------------- API pública
static const size_t MAX_TEXTO = 240;   // largo máximo del mensaje en claro

/** Función que entrega bytes aleatorios para el IV (se asigna desde el sketch). */
typedef uint8_t (*FuenteAzar)();

/**
 * Cifra 'texto' y escribe la trama lista para enviar en 'salida' (terminada en \0).
 * 'salida' debe tener al menos 420 bytes. Devuelve false si el texto es muy largo.
 */
static bool cifrar(const char* texto, char* salida, FuenteAzar azar) {
  iniciar();
  size_t n = strlen(texto);
  if (n > MAX_TEXTO) return false;

  uint8_t iv[16];
  for (int i = 0; i < 16; i++) iv[i] = azar();

  // Padding PKCS#7
  size_t relleno = 16 - (n % 16);
  size_t total = n + relleno;
  uint8_t datos[MAX_TEXTO + 16];
  memcpy(datos, texto, n);
  for (size_t i = n; i < total; i++) datos[i] = (uint8_t)relleno;

  // CBC
  uint8_t previo[16];
  memcpy(previo, iv, 16);
  for (size_t b = 0; b < total; b += 16) {
    for (int i = 0; i < 16; i++) datos[b + i] ^= previo[i];
    cifrarBloque(datos + b);
    memcpy(previo, datos + b, 16);
  }

  uint8_t mac[32];
  hmac(iv, 16, datos, total, mac);

  size_t o = b64Codificar(iv, 16, salida);
  salida[o++] = ':';
  o += b64Codificar(datos, total, salida + o);
  salida[o++] = ':';
  b64Codificar(mac, 32, salida + o);
  return true;
}

/**
 * Verifica y descifra una trama. Escribe el texto en 'salida' (terminado en \0).
 * Devuelve false si la trama es inválida o fue alterada (HMAC incorrecto).
 */
static bool descifrar(const char* trama, char* salida, size_t maxSalida) {
  iniciar();
  const char* p1 = strchr(trama, ':');
  if (!p1) return false;
  const char* p2 = strchr(p1 + 1, ':');
  if (!p2 || strchr(p2 + 1, ':')) return false;

  size_t finMac = strlen(p2 + 1);
  while (finMac > 0 && (p2[finMac] == '\r' || p2[finMac] == '\n' || p2[finMac] == ' ')) finMac--;

  uint8_t iv[16], datos[MAX_TEXTO + 16], mac[32];
  if (b64Decodificar(trama, (size_t)(p1 - trama), iv, 16) != 16) return false;
  int nd = b64Decodificar(p1 + 1, (size_t)(p2 - p1 - 1), datos, sizeof(datos));
  if (nd <= 0 || nd % 16 != 0) return false;
  if (b64Decodificar(p2 + 1, finMac, mac, 32) != 32) return false;

  // Verificación de integridad en tiempo constante
  uint8_t esperado[32];
  hmac(iv, 16, datos, (size_t)nd, esperado);
  uint8_t dif = 0;
  for (int i = 0; i < 32; i++) dif |= (uint8_t)(esperado[i] ^ mac[i]);
  if (dif != 0) return false;

  uint8_t previo[16], actual[16];
  memcpy(previo, iv, 16);
  for (int b = 0; b < nd; b += 16) {
    memcpy(actual, datos + b, 16);
    descifrarBloque(datos + b);
    for (int i = 0; i < 16; i++) datos[b + i] ^= previo[i];
    memcpy(previo, actual, 16);
  }

  uint8_t relleno = datos[nd - 1];
  if (relleno < 1 || relleno > 16) return false;
  for (int i = 0; i < relleno; i++) if (datos[nd - 1 - i] != relleno) return false;
  size_t n = (size_t)nd - relleno;
  if (n + 1 > maxSalida) return false;
  memcpy(salida, datos, n);
  salida[n] = 0;
  return true;
}

}  // namespace cripto
