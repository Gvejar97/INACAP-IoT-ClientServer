// ============================================================================
//  ETAPA 1 - Prueba de la placa (sin conectar nada)
//  Objetivo: comprobar que el computador carga programas en el UNO R4 WiFi.
//  Resultado esperado:
//    - El LED "L" de la placa parpadea cada medio segundo.
//    - En el Monitor Serie (115200 baudios) aparece "Placa OK" con un contador.
// ============================================================================

void setup() {
  pinMode(LED_BUILTIN, OUTPUT);
  Serial.begin(115200);
  while (!Serial && millis() < 3000) { }   // espera el Monitor Serie máximo 3 s
  Serial.println("=== Etapa 1: Placa OK ===");
}

void loop() {
  static unsigned long contador = 0;
  digitalWrite(LED_BUILTIN, HIGH);
  delay(500);
  digitalWrite(LED_BUILTIN, LOW);
  delay(500);
  Serial.print("Placa OK - ciclo ");
  Serial.println(++contador);
}
