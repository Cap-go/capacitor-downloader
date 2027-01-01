const ready = http.get('http://127.0.0.1:18765/wait-ready?' + output.launchId);
if (ready.status !== 200) throw new Error('Downloader panel did not load for ' + MAESTRO_FILENAME);
