const originEl = document.getElementById('origin');
const moduleEl = document.getElementById('moduleStatus');
const fetchEl = document.getElementById('fetchStatus');
const counterEl = document.getElementById('counter');
const jsonPreviewEl = document.getElementById('jsonPreview');

originEl.textContent = location.origin;
moduleEl.textContent = 'Loaded (OK)';
moduleEl.classList.add('ok');

const STORAGE_KEY = 'webshell_demo_counter';
let count = Number(localStorage.getItem(STORAGE_KEY) || '0');
counterEl.textContent = String(count);

document.getElementById('btnInc').addEventListener('click', () => {
  count += 1;
  localStorage.setItem(STORAGE_KEY, String(count));
  counterEl.textContent = String(count);
});

document.getElementById('btnReload').addEventListener('click', () => {
  location.reload();
});

async function loadData() {
  try {
    const res = await fetch('./data.json', { cache: 'no-store' });
    const data = await res.json();
    fetchEl.textContent = `HTTP ${res.status} (CORS: ${res.headers.get('access-control-allow-origin') || 'same-origin'})`;
    fetchEl.classList.add('ok');
    jsonPreviewEl.textContent = JSON.stringify(data, null, 2);
  } catch (err) {
    fetchEl.textContent = `Failed: ${err.message}`;
    fetchEl.classList.add('err');
    jsonPreviewEl.textContent = String(err);
  }
}

loadData();
