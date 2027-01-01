const start = http.get('http://127.0.0.1:18765/start?' + MAESTRO_FILENAME);
if (start.status !== 200) throw new Error('Could not start ' + MAESTRO_FILENAME);
output.launchId = start.body;
