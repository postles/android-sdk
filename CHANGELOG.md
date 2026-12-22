# Changelog

## 1.5.0

- Deeplink redirects to a custom scheme now need that scheme in the new `allowedSchemes` option. Without it, `handle` and `getUriRedirect` ignore any destination that is not `https`. The activity that handles the scheme also needs the `BROWSABLE` category.
- A link counts as a Postles link only when it is `https` and matches the configured host and port. The click request no longer sends the API key or user ids.
- A malformed deeplink, or a deeplink opened before a user is identified, no longer crashes the app.
- In-app messages act on a link only when the user taps it, cannot read local files, and have no DOM storage.
- Request logs redact the `Authorization` header, and the SDK no longer logs URLs or in-app message payloads.
- SDK preferences move to their own `postles` preferences file (existing values are moved over on first launch), and the in-app message cache moves to `noBackupFilesDir`.
- Core no longer depends on `firebase-messaging` or `androidx.browser`. Add them to your app if it uses them directly.
