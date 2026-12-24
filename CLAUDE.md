# WhatPass

App Android para ver pases Apple Wallet (.pkpass). Publicada en Google Play por Glocal Saino. **Repo público.**

- Antes se llamaba **MiWallet**; se renombró a WhatPass porque ese nombre ya lo usaban otros. El applicationId es `com.glocalsaino.whatpass` (no cambiarlo: Google Play lo trata como app distinta); el namespace del código sigue siendo `com.glocalsaino.miwallet` y hay clases como `MiWalletFirebaseService`.
- Basada en PassAndroid (ligi). Integración con PassSource: push FCM + cliente PassKit Web Service (`PassUpdateManager`, `PassReRegisterWorker`); importación por URL y QR (`QrImportActivity`).

- Kotlin, namespace `com.glocalsaino.miwallet`, código en `android/src/main`. Backend en `backend/` (Firebase Functions).
- Claves de firma en `~/keystores/` (nunca en el repo).
- Renderizado: `PassViewActivity` usa `PassViewPKFragment` para tarjetas de embarque y `PassViewFragment` para el resto. Layouts: `main_field_item` (primaryFields), `secondary_field_item`, `auxiliary_field_item`, `strip_overlay_field_item` (primaryFields sobre la tira en coupon/storeCard/event).
- Pases genéricos: etiqueta de primaryFields ENCIMA del valor; storeCard mantiene el valor encima.
- 1.1.12 (versionCode 27): arreglado "Camera is being used after Camera.release()" en `QrImportActivity` / `PassReaderActivity` (cámara se abre en onResume y se libera en onPause).
- 1.1.13 (versionCode 28): en «Validar pase» (`PassReaderActivity`), con código de edición, si la plantilla muestra un campo numérico en el Editor de PassSource, el operador suma/resta una cantidad libre (decimales incluidos). Se hace vía `/pass/editor.php?hashedSerialNumber=…&templateId=…&psEditCode=…` (`PassSourceEditor`), sin `clientHash`; guardar en el editor ya envía el push. El botón «Acción de la plantilla» mantiene el escaneo de siempre.
- La app de Play está firmada por Google (Play App Signing): un APK firmado en local no se instala encima (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`); probar desde Play (prueba interna) o desinstalando.
- Compilar: `./gradlew :android:compileDebugKotlin --console=plain`. Pruebas en móvil real con adb.
