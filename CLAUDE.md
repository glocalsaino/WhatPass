# WhatPass

App Android para ver pases Apple Wallet (.pkpass). Publicada en Google Play por Glocal Saino. **Repo público.**

- Antes se llamaba **MiWallet**; se renombró a WhatPass porque ese nombre ya lo usaban otros. El applicationId es `com.glocalsaino.whatpass` (no cambiarlo: Google Play lo trata como app distinta); el namespace del código sigue siendo `com.glocalsaino.miwallet` y hay clases como `MiWalletFirebaseService`.
- Basada en PassAndroid (ligi). Integración con PassSource: push FCM + cliente PassKit Web Service (`PassUpdateManager`, `PassReRegisterWorker`); importación por URL y QR (`QrImportActivity`).

- Kotlin, namespace `com.glocalsaino.miwallet`, código en `android/src/main`. Backend en `backend/` (Firebase Functions).
- Claves de firma en `~/keystores/` (nunca en el repo).
- Renderizado: `PassViewActivity` usa `PassViewPKFragment` para tarjetas de embarque y `PassViewFragment` para el resto. Layouts: `main_field_item` (primaryFields), `secondary_field_item`, `auxiliary_field_item`, `strip_overlay_field_item` (primaryFields sobre la tira en coupon/storeCard/event).
- Pases genéricos: etiqueta de primaryFields ENCIMA del valor; storeCard mantiene el valor encima.
- 1.1.12 (versionCode 27): arreglado "Camera is being used after Camera.release()" en `QrImportActivity` / `PassReaderActivity` (cámara se abre en onResume y se libera en onPause).
- 1.1.13 (versionCode 28): en «Validar pase» (`PassReaderActivity`), con código de edición, si la plantilla muestra un campo numérico en el Editor de PassSource, el operador suma/resta una cantidad libre (decimales incluidos). Se hace vía `/pass/editor.php?hashedSerialNumber=…&templateId=…&psEditCode=…` (`PassSourceEditor`), sin `clientHash`; guardar en el editor ya envía el push.
- 1.1.14 (versionCode 29): historial de puntos. Cada cambio de «Validar pase» se envía con WorkManager (`PointsMovementWorker`) a `recordPointsMovement` (Firebase, `backend/functions/points.js`, región europe-southwest1, Firestore `pointsMovements`/`pointsTemplates`, reglas cerradas). La función verifica el código en el editor de PassSource y solo guarda los clientId de `POINTS_ALLOWED_CLIENT_IDS` y hosts de `POINTS_ALLOWED_HOSTS` (en `backend/functions/.env`, solo local, no está en git: sin él el despliegue falla). CSV: `exportPointsMovements?templateId=…&code=…[&hashedSerialNumber=…]`. En la tarjeta, el campo con clave MOVIMIENTOS/HISTORIAL/MOVEMENTS/HISTORY (visible en el editor; PassSource no admite vacío, usar un espacio) recibe las 10 últimas líneas. El editor devuelve entidades HTML (`&rarr;`): hay que decodificarlas antes de reenviar el formulario o se guardan literales.
- 1.1.15 (versionCode 30): el saldo nunca puede quedar negativo (la ventana desactiva «Restar» sin saldo y avisa de saldo insuficiente; se vuelve a comprobar con el valor recién leído y `recordPointsMovement` rechaza `after < 0`). Quitado el botón «Acción de la plantilla»: si la tarjeta tiene campo numérico en el editor, no se ejecuta la acción de escaneo de la plantilla.
- La app de Play está firmada por Google (Play App Signing): un APK firmado en local no se instala encima (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`); probar desde Play (prueba interna) o desinstalando.
- Compilar: `./gradlew :android:compileDebugKotlin --console=plain`. Pruebas en móvil real con adb.
