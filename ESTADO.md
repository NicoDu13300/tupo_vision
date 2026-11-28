# Estado del proyecto — 28 nov 2026

Para cualquier sesión de Claude Code que arranque en este repositorio: léelo antes de tocar nada.

## Qué es

Tupo Vision: app Android (Kotlin, paquete `com.keonyrus.tupovision`) para una persona con ~80% de pérdida de visión que lleva gafas Meta con cámara. La app conecta el micrófono y el vídeo de las gafas con Gemini Live (`gemini-3.8-live`, WebSocket bidireccional): el usuario habla, el modelo ve lo que él tiene delante y responde en voz. Hay un modo texto alternativo contra ChatGPT (`Engine.kt`, `FALLBACK_MODELS`). El usuario habla español; móvil Samsung S24.

## Cómo se compila y se instala (sin cable)

No hay USB ni entorno Android local: **todo sale de GitHub Actions**.

- Cada push a `main` lanza `.github/workflows/build.yml`: compila `assembleDebug`, publica el APK en la release `latest` y vuelca el resultado (log, errores, APK) en la rama `ci`.
- Para ver si un build pasó: `git fetch origin ci && git show origin/ci:STATUS` (y `errors.log` / `build-tail.log` en esa rama).
- El usuario instala el APK desde la release `latest` en el móvil.
- No hay registro (logcat) del móvil: los fallos en el dispositivo solo se conocen por lo que el usuario cuenta o por lo que la app muestra/dice. Por eso todos los errores deben decirse en voz.

## Estado real

La app se escribió a ciegas (sin poder ejecutarla) durante dos días. Cada función compila pero casi nada está probado en el dispositivo. Regla acordada: **no añadir funciones nuevas hasta que lo básico sea sólido**, en este orden:

1. Conversar y el modo en espera funcionan siempre.
2. Todos los errores se dicen en voz (cuota, sin conexión, sin GPS…).
3. Cámara solo bajo demanda (la luz de las gafas no se puede ni se debe tapar; cámara apagada = sin luz y menos cuota/batería).
4. Ubicación y rutas, probadas en la calle.

## Fallos observados e hipótesis (sin confirmar, no hay logs)

- **"Suena pero no me responde"**: (a) cuota gratuita de Gemini agotada — el error salía solo en pantalla; (b) Samsung duerme la app en segundo plano y la reinicia sin micrófono — mitigación: Ajustes → Aplicaciones → Tupo Vision → Batería → "Sin restricciones"; (c) la puerta de ruido añadida el 27 nov tapaba la voz floja por Bluetooth.
- **"¿Dónde estoy?" no busca**: si Gemini rechaza el setup completo, la app reintenta con `fullSetup=false` (sin herramientas: ni ubicación ni rutas ni notas) y antes no lo decía; además Android no da ubicación en segundo plano tal como está declarada la app.

## Cambios del 28 nov (esta sesión)

- Quitada la puerta de ruido local en `GeminiLive.micLoop` — la detección de actividad de voz queda del lado de Gemini (`automaticActivityDetection`).
- `Engine.fail()` acepta ahora un texto `spoken` y lo dice por TTS local (`speakAloud`, voz es-ES), de modo que cuota agotada, clave rechazada, conexión rechazada y conexión perdida se anuncian en voz aunque Gemini esté caído.
- Al conectar en modo básico (sin herramientas) la app lo avisa en voz.

## Pendiente

- Cámara bajo demanda ("mira esto", modo guía, leer algo); mientras solo se habla, cámara apagada.
- Ubicación en segundo plano (revisar permisos declarados / foreground service type).
- Probar en la calle ubicación y rutas.
- Confirmar las hipótesis de arriba cuando haya forma de ver registro.
