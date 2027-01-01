const response = http.get('http://127.0.0.1:18765/finish');
if (response.status !== 200) throw new Error('No background transfer in progress');
