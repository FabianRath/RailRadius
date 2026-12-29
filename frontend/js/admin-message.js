// The line of text an admin tab reports its state in, in the error colour when something failed.

export function showMessage(element, text, isError) {
    element.textContent = text;
    element.classList.toggle('is-error', isError);
}
