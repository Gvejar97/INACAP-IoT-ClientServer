// ============================================================================
//  ETAPA 3 - Prueba de WiFi y conexión con la app Servidor (sin sensores)
//
//  Antes de cargar:
//    1. Hotspot del teléfono en banda 2.4 GHz y seguridad WPA2.
//    2. Escriba abajo el nombre y la clave EXACTOS del hotspot.
//    3. Abra la app Servidor e inicie sesión (debe quedar en el panel).
//
//  Resultado esperado en el Monitor Serie (115200):
//    - Lista de redes visibles (su hotspot debe aparecer; si no aparece, está en 5 GHz).
//    - "Conectado al WiFi. IP del Arduino: ..."
//    - "Conectado al servidor ..."  -> en la app Servidor sube "conexiones activas".
// ============================================================================
#include <WiFiS3.h>

// ---------------- CONFIGURACIÓN ----------------
const char* WIFI_NOMBRE = "NOMBRE_DE_TU_HOTSPOT";
const char* WIFI_CLAVE  = "CLAVE_DE_TU_HOTSPOT";
// Vacío = se usa la puerta de enlace (el teléfono que comparte el hotspot es el servidor).
// Si usan otra red WiFi, escriba la IP que muestra la app Servidor, ej: "192.168.1.20"
const char* IP_SERVIDOR = "";
const uint16_t PUERTO = 8888;
// -----------------------------------------------

void setup() {
  Serial.begin(115200);
  while (!Serial && millis() < 3000) { }
  Serial.println("=== Etapa 3: prueba de WiFi ===");

  if (WiFi.status() == WL_NO_MODULE) {
    Serial.println("ERROR: no se encuentra el módulo WiFi. ¿Seleccionó la placa 'UNO R4 WiFi'?");
    while (true) { }
  }
  Serial.print("Firmware WiFi: ");
  Serial.println(WiFi.firmwareVersion());

  Serial.println("Buscando redes (solo se ven las de 2.4 GHz)...");
  int n = WiFi.scanNetworks();
  bool encontrada = false;
  for (int i = 0; i < n; i++) {
    Serial.print("  - ");
    Serial.print(WiFi.SSID(i));
    Serial.print("  (señal ");
    Serial.print(WiFi.RSSI(i));
    Serial.println(" dBm)");
    if (strcmp(WiFi.SSID(i), WIFI_NOMBRE) == 0) encontrada = true;
  }
  if (!encontrada) {
    Serial.println("¡ATENCIÓN! Su red no aparece: revise que el hotspot esté en 2.4 GHz y el nombre exacto.");
  }
}

void loop() {
  if (WiFi.status() != WL_CONNECTED) {
    Serial.print("Conectando a '");
    Serial.print(WIFI_NOMBRE);
    Serial.println("'...");
    WiFi.begin(WIFI_NOMBRE, WIFI_CLAVE);
    unsigned long inicio = millis();
    while (WiFi.localIP() == IPAddress(0, 0, 0, 0) && millis() - inicio < 8000) delay(250);
    if (WiFi.status() != WL_CONNECTED) {
      Serial.println("No se pudo conectar. Revise nombre/clave, banda 2.4 GHz y WPA2. Reintento en 5 s.");
      delay(5000);
      return;
    }
    Serial.print("Conectado al WiFi. IP del Arduino: ");
    Serial.print(WiFi.localIP());
    Serial.print(" | Puerta de enlace (teléfono): ");
    Serial.println(WiFi.gatewayIP());
  }

  IPAddress servidor;
  if (strlen(IP_SERVIDOR) > 0) servidor.fromString(IP_SERVIDOR);
  else servidor = WiFi.gatewayIP();

  Serial.print("Conectando al servidor ");
  Serial.print(servidor);
  Serial.print(":");
  Serial.println(PUERTO);

  WiFiClient cliente;
  if (cliente.connect(servidor, PUERTO)) {
    Serial.println("¡Conectado al servidor! Mire 'conexiones activas' en la app (se mantiene 10 s).");
    delay(10000);
    cliente.stop();
    Serial.println("Conexión cerrada. Se repite en 5 s.");
  } else {
    Serial.println("No se pudo conectar al servidor. ¿La app Servidor está abierta en el panel?");
    Serial.println("¿El permiso de red local está concedido? ¿La IP es la correcta?");
  }
  delay(5000);
}
