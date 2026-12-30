if (http.get('http://127.0.0.1:18765/arm').status !== 200) throw new Error('No live transfer before kill');
