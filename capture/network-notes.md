# Izly CreateQrCodeImg notes (captured November 2026)
Page: https://mon-espace.izly.fr/Home/GenerateQRCode (after clicking sidebar "Payer")

## Script srcs on page
- https://tags.tiqcdn.com/utag/natixis/ntx-nps-w-xpollens-izly/prod/utag.js
- /Scripts/jquery-3.0.0.js
- /Scripts/bootstrap.bundle.js
- /Scripts/js/libs/he.js
- /Scripts/js/custom/commonHelpers.js
- /Scripts/adobe.analytics.js
- //tags.tiqcdn.com/utag/natixis/ntx-nps-w-xpollens-izly/prod/utag.3.js?utv=ut4.53.202511240934
- /Scripts/user.dropdown.js
(The QR logic is in an INLINE script; no form, no antiforgery token on the page.)

## Inline JS (key part)
urlCreateQrCodeImg = "/Home/CreateQrCodeImg"; urlGenerateQrCodePdf = "/Home/GenerateQrCodePdf"
$.post(urlCreateQrCodeImg, { numberOfQrCodes: number })   // number = 1,2,3
 .done(data => { if data=='SessionExpired' -> /Home/SessionExpired;
     validityDate = data.validityDate; FetchImg(data.images) })   // images = base64 PNG strings
 .fail: JSON Code 140/141 => session expired
PDF: fetch POST /Home/GenerateQrCodePdf, JSON {QrCode1,QrCode2,QrCode3,EndValidityDate}.

## Observed request
POST https://mon-espace.izly.fr/Home/CreateQrCodeImg
Content-Type: application/x-www-form-urlencoded; charset=UTF-8
X-Requested-With: XMLHttpRequest
Referer: https://mon-espace.izly.fr/Home/GenerateQRCode
Accept: */*
Body: numberOfQrCodes=1   (form field; body not exposed by Playwright but matches the JS)
No RequestVerificationToken / __RequestVerificationToken header or field. Auth = session cookie only.
Response: 200 application/json; {validityDate:"dd/MM/yyyy HH:mm:ss", images:[base64 png,...]}

## Result
QR generated; validity shown as "dd/MM/yyyy HH:mm:ss" about 10 min after generation. Final URL unchanged.
