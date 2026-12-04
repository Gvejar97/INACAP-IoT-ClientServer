# Sistema IoT Cliente-Servidor (INACAP)

Proyecto desarrollado para la asignatura de arquitectura IoT, implementando comunicación bidireccional mediante Sockets TCP cifrados y persistencia de datos local con SQLite en Android.

## Arquitectura del Sistema

```
Arduino UNO R4 WiFi ──(TCP cifrado, conexión persistente)──► App SERVIDOR (hub)
   sensores / actuador ◄──────── órdenes VENT:ON / VENT:OFF ───┘      ▲
                                                                       │ TCP cifrado
                                         App CLIENTE (tablet) ─────────┘ datos manuales + control remoto
```

- **Servidor (`ServidorIoT` - Teléfono Android):** hub central. Escucha en el puerto `8888`, atiende varias conexiones a la vez (un hilo por conexión), mantiene abierta la conexión con el Arduino para poder enviarle órdenes, muestra los datos en tiempo real, guarda todo en SQLite y ofrece un historial de eventos.
- **Cliente (`Cliente` - Tablet Android):** envía tramas de sensores ingresadas manualmente y órdenes al actuador a través del servidor. Funciona sin conexión guardando las tramas en una cola local.
- **Nodo Arduino (Unidad 3):** se identifica con `ID:ARDUINO`, envía lecturas periódicas y ejecuta órdenes del servidor.

## Protocolo

Cada mensaje es una línea de texto cifrada (ver Seguridad). Contenido en claro:

| Dirección | Mensaje | Significado |
|---|---|---|
| Arduino → Servidor | `ID:ARDUINO` | Se identifica como nodo; la conexión queda abierta |
| Arduino → Servidor | `TEMP:24.5\|PUERTA:Cerrada\|VENT:OFF` | Lectura de sensores (cada pocos segundos, sirve también de latido) |
| Arduino → Servidor | `ACK:VENT:ON` | Confirma que ejecutó la orden |
| Servidor → Arduino | `VENT:ON` / `VENT:OFF` | Orden al actuador |
| Cliente → Servidor | `TEMP:24.5\|PUERTA:Abierta\|TS:<epoch ms>` | Dato manual; `TS` = hora de captura |
| Cliente → Servidor | `CMD:VENT:ON` | Orden que el servidor reenvía al Arduino |
| Servidor → Cliente | `OK` / `ERROR:FORMATO` / `ERROR:CIFRADO` / `ERROR:SIN_NODO` / `ERROR:COMANDO` | Confirmación real de recepción |

## Seguridad (ISO/IEC 27001 / 27400)

| Control | Implementación |
|---|---|
| Confidencialidad de las tramas | AES-128-CBC con IV aleatorio por mensaje (`CryptoUtil`) |
| Integridad y autenticidad | HMAC-SHA256 sobre IV + texto cifrado; tramas alteradas o sin cifrar se rechazan y se registran |
| Autenticación | Usuarios en SQLite con contraseña hasheada (PBKDF2 + sal aleatoria), nunca en texto plano |
| Control de acceso | Bloqueo de 30 s tras 3 intentos fallidos; mensaje de error genérico |
| Validación de entradas | Rangos de temperatura, valores de puerta, largo máximo de trama, lista blanca de comandos, consultas SQL parametrizadas |
| Disponibilidad | Límite de conexiones simultáneas, tiempo límite por conexión, detección de nodo caído |
| Registro y auditoría | Historial de datos, comandos, conexiones y tramas rechazadas |
| Protección de datos | `allowBackup=false`: la base de datos no sale del dispositivo por respaldos |

Formato en el cable: `base64(IV):base64(CIFRADO):base64(HMAC)`. Las claves son pre-compartidas (PSK) y deben ser idénticas en servidor, cliente y Arduino.

**Credenciales iniciales del servidor:** usuario `admin`, contraseña `Inacap2026!`.

## Continuidad operativa

- **Aviso inmediato de pérdida de red** en ambas apps (banner rojo).
- **Cliente sin conexión:** las tramas se guardan en SQLite (`cliente_cola.db`) y se sincronizan automáticamente al volver el WiFi, conservando la hora real de captura.
- **Las órdenes a actuadores no se encolan:** ejecutar una orden antigua más tarde podría ser peligroso.
- **Envíos con tiempo límite (5 s) y botón Cancelar.**
- **Servidor:** si el Arduino no envía nada en 20 s se marca como desconectado; el Arduino se reconecta solo.

## Nodo Arduino (Unidad 3)

Placa **Arduino UNO R4 WiFi**. Sketches en la carpeta `Arduino/`, por etapas:

| Sketch | Propósito |
|---|---|
| `01_prueba_placa` | Verifica la carga de programas (LED "L" + Monitor Serie) |
| `02_prueba_sensores` | Prueba sensores y semáforo sin WiFi; comandos `ON`/`OFF` por serial |
| `03_prueba_wifi` | Prueba la conexión al hotspot y al servidor (puerto 8888) |
| `04_invernadero_iot` | **Versión final**: sensores, actuador, cifrado, reconexión, contingencia y consola serial |

**Conexiones**

| Módulo | Pin del módulo | Arduino |
|---|---|---|
| DHT11 (temperatura y humedad) | S / + / − | D2 / 5V / GND |
| Sensor IR de proximidad (puerta) | OUT / VCC / GND | D3 / 5V / GND |
| Semáforo LED Keyes | R / Y / G / GND | D9 / D10 / D11 / GND |
| Actuador "ventilador" | LED "L" integrado (o relé en D7) | D13 / D7 |

**Comportamiento**

- Envía cada 5 s `TEMP|HUM|PUERTA|VENT|MODO` cifrado; ejecuta `VENT:ON`/`VENT:OFF` y confirma con `ACK`.
- Semáforo: verde normal · amarillo temperatura ≥ 30 °C · rojo puerta abierta · amarillo parpadeando sin servidor.
- Contingencia: sin servidor por 15 s pasa a modo automático (ventilador por umbral con histéresis de 1 °C) y guarda hasta 20 lecturas (cada 30 s, con hora NTP) que sincroniza al reconectar.
- Consola serial de mantenimiento (115200 baudios): `ESTADO`, `VENT:ON`, `VENT:OFF`, `AYUDA`; lista blanca y largo máximo por línea.
- Cifrado propio y autocontenido (`cripto_iot.h`): AES-128-CBC + HMAC-SHA256, compatible byte a byte con `CryptoUtil.kt`.
- Energía: lecturas cada 2 s, envíos cada 5 s, sin respuesta del servidor por dato; la app Cliente consulta el estado solo con la pantalla activa.

## Tecnologías Utilizadas
- Kotlin / Android Studio
- Sockets TCP (`java.net`)
- SQLite (Base de datos local en Android)
- `javax.crypto` (AES, HMAC-SHA256, PBKDF2)
- Arquitectura Cliente-Servidor en red local Wi-Fi
- Arduino UNO R4 WiFi (librerías WiFiS3 y DHT sensor library de Adafruit)
