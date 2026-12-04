// ============================================================================
//  ETAPA 4 - Nodo IoT Invernadero (versión final)
//  Arduino UNO R4 WiFi  <->  App Servidor (Android), TCP puerto 8888, tramas cifradas
//
//  Qué hace:
//   - Lee temperatura/humedad (DHT11) y estado de la puerta (sensor IR).
//   - Se conecta al WiFi y al servidor, se identifica con "ID:ARDUINO".
//   - Envía cada 5 s:  TEMP:24.5|HUM:50|PUERTA:Cerrada|VENT:OFF|MODO:MANUAL
//   - Recibe órdenes "VENT:ON" / "VENT:OFF" y responde "ACK:VENT:ON" / "ACK:VENT:OFF".
//   - Todo viaja cifrado con AES-128 + HMAC-SHA256 (cripto_iot.h), igual que las apps.
//
//  Continuidad operativa (plan de contingencia):
//   - Reconexión automática al WiFi y al servidor cada 5 s.
//   - Si pierde el servidor por más de 15 s pasa a MODO AUTOMÁTICO:
//     enciende el ventilador si la temperatura >= TEMP_ALTA y lo apaga al bajar 1 °C.
//   - Mientras no hay conexión guarda una lectura cada 30 s (máx. 20) y las envía
//     al reconectar, con la hora real de captura (TS), para que el historial quede completo.
//
//  Semáforo:  verde = todo normal | amarillo = temperatura alta | rojo = puerta abierta
//             amarillo PARPADEANDO = sin conexión con el servidor (modo contingencia)
//
//  Ahorro de energía: lecturas cada 2 s, envíos cada 5 s (no continuos), el Arduino no
//  espera respuesta del servidor por cada dato y el buffer offline guarda solo cada 30 s.
// ============================================================================
#include <WiFiS3.h>
#include "cripto_iot.h"

// ======================= CONFIGURACIÓN (EDITAR AQUÍ) =======================
const char* WIFI_NOMBRE = "NOMBRE_DE_TU_HOTSPOT";
const char* WIFI_CLAVE  = "CLAVE_DE_TU_HOTSPOT";
// Vacío = usa la puerta de enlace (el teléfono que comparte el hotspot es el servidor).
// Con otra red WiFi, escriba la IP que muestra la app Servidor, ej: "192.168.1.20"
const char* IP_SERVIDOR = "";
const uint16_t PUERTO = 8888;

// 1 = DHT11 (módulo azul, librería "DHT sensor library")  |  0 = "Analog temp" en A0
#define USAR_DHT11 1

const int PIN_DHT      = 2;
const int PIN_IR       = 3;
const int PIN_RELE     = 7;     // relé del ventilador (opcional: el LED "L" de la placa también lo indica)
const int PIN_ROJO     = 9;
const int PIN_AMARILLO = 10;
const int PIN_VERDE    = 11;
const int PIN_TEMP_ANALOGICA = A0;

const int  NIVEL_PUERTA_CERRADA = LOW;   // cambiar a HIGH si el sensor IR funciona al revés
const bool RELE_ACTIVO_ALTO     = true;  // cambiar a false si el relé funciona al revés
const float TEMP_ALTA = 30.0;            // mismo umbral que la app Servidor

const unsigned long LECTURA_MS        = 2000;
const unsigned long ENVIO_MS          = 5000;   // el servidor da por caído al nodo tras 20 s sin datos
const unsigned long REINTENTO_MS      = 5000;
const unsigned long AUTO_TRAS_MS      = 15000;  // tiempo sin servidor antes del modo automático
const unsigned long BUFFER_MS         = 30000;
// ===========================================================================

#if USAR_DHT11
#include <DHT.h>
DHT dht(PIN_DHT, DHT11);
#endif

WiFiClient cliente;
bool conectado = false;
bool ventilador = false;
bool modoAuto = false;
float temperatura = NAN;
float humedad = NAN;
bool puertaAbierta = false;

unsigned long tLectura = 0, tEnvio = 0, tReintento = 0, tBuffer = 0;
unsigned long tUltimaConexion = 0;   // última vez que hubo conexión con el servidor

// Hora real (NTP a través del WiFi) para marcar las lecturas guardadas sin conexión
unsigned long epochBase = 0, millisBase = 0;

// Buffer de lecturas sin conexión
struct Lectura { float temp; float hum; bool abierta; unsigned long epoch; };
const int MAX_BUFFER = 20;
Lectura buffer[MAX_BUFFER];
int enBuffer = 0;

// Recepción de líneas
char lineaRx[512];
size_t largoRx = 0;

// --------------------------------------------------------------------------- utilidades

uint8_t azarIV() { return (uint8_t)random(256); }

unsigned long epochActual() {
  if (epochBase == 0) return 0;
  return epochBase + (millis() - millisBase) / 1000;
}

void obtenerHora() {
  if (epochBase != 0) return;
  unsigned long t = WiFi.getTime();   // segundos desde 1970 (requiere Internet en el hotspot)
  if (t > 1700000000UL) {
    epochBase = t;
    millisBase = millis();
    Serial.println("[HORA] Hora obtenida por NTP");
  }
}

void ponerVentilador(bool encendido) {
  ventilador = encendido;
  digitalWrite(PIN_RELE, (encendido == RELE_ACTIVO_ALTO) ? HIGH : LOW);
  digitalWrite(LED_BUILTIN, encendido ? HIGH : LOW);
}

void semaforo(bool rojo, bool amarillo, bool verde) {
  digitalWrite(PIN_ROJO, rojo ? HIGH : LOW);
  digitalWrite(PIN_AMARILLO, amarillo ? HIGH : LOW);
  digitalWrite(PIN_VERDE, verde ? HIGH : LOW);
}

// --------------------------------------------------------------------------- sensores

void leerSensores() {
#if USAR_DHT11
  float t = dht.readTemperature();
  float h = dht.readHumidity();
#else
  float h = NAN;
  float t = NAN;
  int raw = analogRead(PIN_TEMP_ANALOGICA);
  if (raw > 0 && raw < 1023) {
    float R = 10000.0 * (1023.0 / raw - 1.0);   // si la temperatura sale al revés: 10000.0 / (1023.0/raw - 1.0)
    float logR = log(R);
    t = 1.0 / (0.001129148 + (0.000234125 + 0.0000000876741 * logR * logR) * logR) - 273.15;
  }
#endif
  // Una lectura fallida no borra la última válida (el DHT11 a veces falla una vez)
  if (!isnan(t) && t > -40 && t < 85) temperatura = t;
  if (!isnan(h)) humedad = h;
  puertaAbierta = digitalRead(PIN_IR) != NIVEL_PUERTA_CERRADA;
}

String armarTrama(float t, float h, bool abierta, unsigned long epoch) {
  String s = "";
  if (!isnan(t)) { s += "TEMP:"; s += String(t, 1); s += "|"; }
  if (!isnan(h)) { s += "HUM:";  s += String(h, 0); s += "|"; }
  s += "PUERTA:";
  s += abierta ? "Abierta" : "Cerrada";
  s += "|VENT:";
  s += ventilador ? "ON" : "OFF";
  s += "|MODO:";
  s += modoAuto ? "AUTO" : "MANUAL";
  if (epoch != 0) { s += "|TS:"; s += String(epoch); s += "000"; }   // el servidor espera milisegundos
  return s;
}

// --------------------------------------------------------------------------- comunicación

void marcarDesconexion(const char* motivo) {
  if (conectado) {
    Serial.print("[RED] Conexión con el servidor perdida: ");
    Serial.println(motivo);
  }
  conectado = false;
  cliente.stop();
  largoRx = 0;
  tBuffer = millis();
}

bool enviarCifrado(const String& texto) {
  static char trama[420];
  if (!cripto::cifrar(texto.c_str(), trama, azarIV)) return false;
  size_t escritos = cliente.print(trama);
  escritos += cliente.print('\n');
  if (escritos == 0) {
    marcarDesconexion("no se pudo escribir");
    return false;
  }
  Serial.print("[TX] ");
  Serial.println(texto);
  return true;
}

IPAddress ipDelServidor() {
  IPAddress ip;
  if (strlen(IP_SERVIDOR) > 0 && ip.fromString(IP_SERVIDOR)) return ip;
  return WiFi.gatewayIP();
}

void intentarConexion() {
  if (WiFi.status() != WL_CONNECTED) {
    Serial.print("[WIFI] Conectando a '");
    Serial.print(WIFI_NOMBRE);
    Serial.println("'...");
    WiFi.disconnect();
    WiFi.begin(WIFI_NOMBRE, WIFI_CLAVE);
    unsigned long inicio = millis();
    while (WiFi.localIP() == IPAddress(0, 0, 0, 0) && millis() - inicio < 8000) delay(200);
    if (WiFi.status() != WL_CONNECTED) {
      Serial.println("[WIFI] Sin conexión (¿hotspot en 2.4 GHz y WPA2?). Reintento en 5 s.");
      return;
    }
    Serial.print("[WIFI] Conectado. IP Arduino: ");
    Serial.println(WiFi.localIP());
  }

  obtenerHora();

  IPAddress servidor = ipDelServidor();
  Serial.print("[RED] Conectando al servidor ");
  Serial.println(servidor);
  if (!cliente.connect(servidor, PUERTO)) {
    Serial.println("[RED] Servidor no disponible. Reintento en 5 s.");
    return;
  }

  conectado = true;
  tUltimaConexion = millis();
  largoRx = 0;
  if (modoAuto) Serial.println("[MODO] Servidor recuperado: vuelve el control MANUAL desde la app");
  modoAuto = false;
  Serial.println("[RED] Conectado al servidor");

  enviarCifrado("ID:ARDUINO");

  // Se envía lo guardado durante la desconexión (con su hora real de captura)
  if (enBuffer > 0) {
    Serial.print("[BUFFER] Sincronizando ");
    Serial.print(enBuffer);
    Serial.println(" lecturas guardadas");
    for (int i = 0; i < enBuffer && conectado; i++) {
      enviarCifrado(armarTrama(buffer[i].temp, buffer[i].hum, buffer[i].abierta, buffer[i].epoch));
      delay(50);
    }
    if (conectado) enBuffer = 0;
  }

  enviarCifrado(armarTrama(temperatura, humedad, puertaAbierta, 0));
  tEnvio = millis();
}

void manejarLinea(const char* linea) {
  static char texto[260];
  if (!cripto::descifrar(linea, texto, sizeof(texto))) {
    Serial.println("[SEGURIDAD] Trama rechazada (sin cifrar o alterada)");
    return;
  }
  Serial.print("[RX] ");
  Serial.println(texto);

  // Lista blanca: solo se aceptan estas órdenes
  if (strcmp(texto, "VENT:ON") == 0) {
    ponerVentilador(true);
    enviarCifrado("ACK:VENT:ON");
  } else if (strcmp(texto, "VENT:OFF") == 0) {
    ponerVentilador(false);
    enviarCifrado("ACK:VENT:OFF");
  }
  // "OK" / "ERROR:..." u otros mensajes se ignoran
}

void recibir() {
  while (cliente.available()) {
    char c = (char)cliente.read();
    if (c == '\n') {
      lineaRx[largoRx] = 0;
      if (largoRx > 0) manejarLinea(lineaRx);
      largoRx = 0;
    } else if (c != '\r') {
      if (largoRx < sizeof(lineaRx) - 1) lineaRx[largoRx++] = c;
      else largoRx = 0;   // línea demasiado larga: se descarta (protección)
    }
  }
}

// --------------------------------------------------------------------------- consola serial
// Mantenimiento local por el puerto serial (USB). Programación segura:
//  - largo máximo por línea (lo que excede se descarta),
//  - lista blanca de comandos (cualquier otro se rechaza y se informa),
//  - las órdenes locales se reportan al servidor (ACK) para que el historial quede completo.
// Comandos: ESTADO | VENT:ON | VENT:OFF | AYUDA

char lineaSerial[33];
size_t largoSerial = 0;

void imprimirEstado() {
  Serial.println("----- ESTADO DEL NODO -----");
  Serial.print("WiFi: ");     Serial.println(WiFi.status() == WL_CONNECTED ? "conectado" : "desconectado");
  Serial.print("Servidor: "); Serial.println(conectado ? "conectado" : "desconectado");
  Serial.print("Modo: ");     Serial.println(modoAuto ? "AUTOMATICO (contingencia)" : "MANUAL (app)");
  Serial.print("Temp: ");     if (isnan(temperatura)) Serial.println("--"); else { Serial.print(temperatura, 1); Serial.println(" C"); }
  Serial.print("Humedad: ");  if (isnan(humedad)) Serial.println("--"); else { Serial.print(humedad, 0); Serial.println(" %"); }
  Serial.print("Puerta: ");   Serial.println(puertaAbierta ? "Abierta" : "Cerrada");
  Serial.print("Ventilador: "); Serial.println(ventilador ? "ON" : "OFF");
  Serial.print("Lecturas en buffer: "); Serial.println(enBuffer);
  Serial.println("---------------------------");
}

void ejecutarComandoSerial(const char* cmd) {
  if (strcmp(cmd, "ESTADO") == 0) {
    imprimirEstado();
  } else if (strcmp(cmd, "VENT:ON") == 0 || strcmp(cmd, "VENT:OFF") == 0) {
    bool encender = strcmp(cmd, "VENT:ON") == 0;
    ponerVentilador(encender);
    Serial.print("[SERIAL] Ventilador ");
    Serial.println(encender ? "ENCENDIDO (orden local)" : "APAGADO (orden local)");
    if (conectado) enviarCifrado(encender ? "ACK:VENT:ON" : "ACK:VENT:OFF");
  } else if (strcmp(cmd, "AYUDA") == 0) {
    Serial.println("Comandos: ESTADO | VENT:ON | VENT:OFF | AYUDA");
  } else {
    Serial.print("[SERIAL] Comando rechazado (no permitido): ");
    Serial.println(cmd);
  }
}

void leerSerial() {
  while (Serial.available()) {
    char c = (char)Serial.read();
    if (c == '\n' || c == '\r') {
      if (largoSerial > 0) {
        lineaSerial[largoSerial] = 0;
        for (size_t i = 0; i < largoSerial; i++) lineaSerial[i] = (char)toupper(lineaSerial[i]);
        ejecutarComandoSerial(lineaSerial);
      }
      largoSerial = 0;
    } else if (largoSerial < sizeof(lineaSerial) - 1) {
      lineaSerial[largoSerial++] = c;
    } else {
      largoSerial = 0;   // línea demasiado larga: se descarta completa
      Serial.println("[SERIAL] Línea demasiado larga: descartada");
    }
  }
}

// --------------------------------------------------------------------------- contingencia

void contingencia() {
  unsigned long ahora = millis();

  if (!modoAuto && ahora - tUltimaConexion >= AUTO_TRAS_MS) {
    modoAuto = true;
    Serial.println("[MODO] Sin servidor: modo AUTOMÁTICO activado");
  }
  if (modoAuto && !isnan(temperatura)) {
    if (!ventilador && temperatura >= TEMP_ALTA) {
      ponerVentilador(true);
      Serial.println("[AUTO] Temperatura alta: ventilador ENCENDIDO");
    } else if (ventilador && temperatura <= TEMP_ALTA - 1.0) {
      ponerVentilador(false);
      Serial.println("[AUTO] Temperatura normal: ventilador APAGADO");
    }
  }

  if (ahora - tBuffer >= BUFFER_MS) {
    tBuffer = ahora;
    if (enBuffer == MAX_BUFFER) {             // lleno: se descarta la más antigua
      for (int i = 1; i < MAX_BUFFER; i++) buffer[i - 1] = buffer[i];
      enBuffer--;
    }
    buffer[enBuffer++] = { temperatura, humedad, puertaAbierta, epochActual() };
    Serial.print("[BUFFER] Lectura guardada sin conexión (");
    Serial.print(enBuffer);
    Serial.println(")");
  }
}

void actualizarSemaforo() {
  if (!conectado) {
    bool encendido = (millis() / 500) % 2 == 0;   // amarillo parpadeando
    semaforo(false, encendido, false);
  } else if (puertaAbierta) {
    semaforo(true, false, false);
  } else if (!isnan(temperatura) && temperatura >= TEMP_ALTA) {
    semaforo(false, true, false);
  } else {
    semaforo(false, false, true);
  }
}

// --------------------------------------------------------------------------- setup / loop

void setup() {
  Serial.begin(115200);
  while (!Serial && millis() < 3000) { }
  Serial.println("=== Nodo IoT Invernadero ===");
  Serial.println("Consola serial: escriba AYUDA para ver los comandos");

  pinMode(PIN_IR, INPUT);
  pinMode(PIN_RELE, OUTPUT);
  pinMode(LED_BUILTIN, OUTPUT);
  pinMode(PIN_ROJO, OUTPUT);
  pinMode(PIN_AMARILLO, OUTPUT);
  pinMode(PIN_VERDE, OUTPUT);
  ponerVentilador(false);
  semaforo(false, false, false);

  // Semilla aleatoria para los IV del cifrado (ruido de un pin analógico libre + tiempo)
  randomSeed((unsigned long)analogRead(A3) ^ (unsigned long)micros());

#if USAR_DHT11
  dht.begin();
#endif

  if (WiFi.status() == WL_NO_MODULE) {
    Serial.println("ERROR: no se encuentra el módulo WiFi");
    while (true) { semaforo(true, false, false); }
  }

  leerSensores();
  tUltimaConexion = millis();
  tBuffer = millis();
}

void loop() {
  unsigned long ahora = millis();

  if (ahora - tLectura >= LECTURA_MS) {
    tLectura = ahora;
    leerSensores();
  }

  if (conectado) {
    if (!cliente.connected()) {
      marcarDesconexion("el servidor cerró la conexión");
    } else {
      tUltimaConexion = ahora;
      recibir();
      if (conectado && ahora - tEnvio >= ENVIO_MS) {
        tEnvio = ahora;
        enviarCifrado(armarTrama(temperatura, humedad, puertaAbierta, 0));
      }
    }
  } else {
    contingencia();
    if (ahora - tReintento >= REINTENTO_MS) {
      tReintento = ahora;
      intentarConexion();
    }
  }

  leerSerial();
  actualizarSemaforo();
}
