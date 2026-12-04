// ============================================================================
//  ETAPA 2 - Prueba de sensores y actuadores (sin WiFi)
//
//  Conexiones (ver GUIA):
//    Sensor temp/humedad DHT11 (módulo azul):  S -> D2   |  + (centro) -> 5V  |  - -> GND
//    Sensor IR de proximidad (puerta):         OUT -> D3 |  VCC -> 5V         |  GND -> GND
//    Semáforo LED:                             R -> D9   |  Y -> D10  |  G -> D11  |  GND -> GND
//    Relé (opcional, para ventilador):         S -> D7   |  + -> 5V           |  - -> GND
//
//  Resultado esperado en el Monitor Serie (115200):
//    Temp: 23.0 °C | Hum: 48 % | Puerta: CERRADA | Ventilador: OFF
//  Semáforo:  verde = normal, amarillo = temperatura alta, rojo = puerta abierta.
//  Escriba ON u OFF en el Monitor Serie (y Enter) para probar el relé / LED de la placa.
// ============================================================================

// ---- ¿Qué sensor de temperatura usa? -------------------------------------
// 1 = DHT11 (módulo azul "temp and humidity", necesita la librería "DHT sensor library")
// 0 = "Analog temp" del kit (KY-013, sin librería), conectado en A0
#define USAR_DHT11 1

#if USAR_DHT11
#include <DHT.h>
#endif

const int PIN_DHT      = 2;
const int PIN_IR       = 3;
const int PIN_RELE     = 7;
const int PIN_ROJO     = 9;
const int PIN_AMARILLO = 10;
const int PIN_VERDE    = 11;
const int PIN_TEMP_ANALOGICA = A0;

// El sensor IR entrega LOW cuando detecta algo delante (puerta cerrada frente a él).
// Si en su caso funciona al revés, cambie LOW por HIGH.
const int NIVEL_PUERTA_CERRADA = LOW;

// La mayoría de los relés del kit se activan con HIGH. Si funciona al revés, ponga false.
const bool RELE_ACTIVO_ALTO = true;

const float TEMP_ALTA = 30.0;

#if USAR_DHT11
DHT dht(PIN_DHT, DHT11);
#endif

bool ventilador = false;

float leerTemperatura(float &humedad) {
#if USAR_DHT11
  humedad = dht.readHumidity();
  return dht.readTemperature();
#else
  humedad = NAN;
  int raw = analogRead(PIN_TEMP_ANALOGICA);
  if (raw <= 0 || raw >= 1023) return NAN;
  // KY-013: termistor NTC 10k. Si al calentarlo con los dedos la temperatura BAJA,
  // reemplace la línea de R por:  float R = 10000.0 / (1023.0 / raw - 1.0);
  float R = 10000.0 * (1023.0 / raw - 1.0);
  float logR = log(R);
  float kelvin = 1.0 / (0.001129148 + (0.000234125 + 0.0000000876741 * logR * logR) * logR);
  return kelvin - 273.15;
#endif
}

void ponerVentilador(bool encendido) {
  ventilador = encendido;
  digitalWrite(PIN_RELE, (encendido == RELE_ACTIVO_ALTO) ? HIGH : LOW);
  digitalWrite(LED_BUILTIN, encendido ? HIGH : LOW);   // el LED "L" de la placa lo refleja
}

void semaforo(bool rojo, bool amarillo, bool verde) {
  digitalWrite(PIN_ROJO, rojo ? HIGH : LOW);
  digitalWrite(PIN_AMARILLO, amarillo ? HIGH : LOW);
  digitalWrite(PIN_VERDE, verde ? HIGH : LOW);
}

void setup() {
  Serial.begin(115200);
  while (!Serial && millis() < 3000) { }

  pinMode(PIN_IR, INPUT);
  pinMode(PIN_RELE, OUTPUT);
  pinMode(LED_BUILTIN, OUTPUT);
  pinMode(PIN_ROJO, OUTPUT);
  pinMode(PIN_AMARILLO, OUTPUT);
  pinMode(PIN_VERDE, OUTPUT);
  ponerVentilador(false);

#if USAR_DHT11
  dht.begin();
#endif

  Serial.println("=== Etapa 2: prueba de sensores ===");
  // Prueba inicial del semáforo: rojo, amarillo, verde
  semaforo(true, false, false);  delay(400);
  semaforo(false, true, false);  delay(400);
  semaforo(false, false, true);  delay(400);
  semaforo(false, false, false);
  Serial.println("Escriba ON u OFF y presione Enter para probar el actuador.");
}

void loop() {
  // Comandos desde el Monitor Serie
  if (Serial.available()) {
    String cmd = Serial.readStringUntil('\n');
    cmd.trim();
    cmd.toUpperCase();
    if (cmd == "ON")  { ponerVentilador(true);  Serial.println(">> Actuador ENCENDIDO"); }
    if (cmd == "OFF") { ponerVentilador(false); Serial.println(">> Actuador APAGADO"); }
  }

  static unsigned long ultimaLectura = 0;
  if (millis() - ultimaLectura >= 2000) {      // el DHT11 no admite lecturas más rápidas
    ultimaLectura = millis();

    float humedad;
    float temp = leerTemperatura(humedad);
    bool puertaAbierta = digitalRead(PIN_IR) != NIVEL_PUERTA_CERRADA;

    Serial.print("Temp: ");
    if (isnan(temp)) Serial.print("ERROR (revise el cable S y la librería)");
    else { Serial.print(temp, 1); Serial.print(" °C"); }
    Serial.print(" | Hum: ");
    if (isnan(humedad)) Serial.print("--"); else { Serial.print(humedad, 0); Serial.print(" %"); }
    Serial.print(" | Puerta: ");
    Serial.print(puertaAbierta ? "ABIERTA" : "CERRADA");
    Serial.print(" | Ventilador: ");
    Serial.println(ventilador ? "ON" : "OFF");

    if (puertaAbierta)                         semaforo(true, false, false);
    else if (!isnan(temp) && temp >= TEMP_ALTA) semaforo(false, true, false);
    else                                       semaforo(false, false, true);
  }
}
