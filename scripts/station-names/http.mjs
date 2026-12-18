export async function postForm(url, fields, accept) {
  const response = await fetch(url, {
    method: 'POST',
    headers: {
      Accept: accept,
      'Content-Type': 'application/x-www-form-urlencoded',
    },
    body: new URLSearchParams(fields),
  });
  if (!response.ok) throw new Error(`HTTP ${response.status} for ${url}`);
  return response.json();
}
