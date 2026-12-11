package chasmwasm

/**
 * Entry point of the chasm driver.
 *
 * The bootstrap (dist/bootstrap.js) has already loaded the real guest glue
 * (import-object.mjs, skiko.mjs) in the browser before this runs. main()
 * decodes the compose wasm in the chasm interpreter, bridges all its imports
 * to the real browser environment and invokes `_start`.
 */
fun main() {
    ChasmBridge().boot()
}
