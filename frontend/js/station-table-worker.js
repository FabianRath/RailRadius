// Unpacks the names by area (#481) beside the page: each request is a nameService request with an id, answered
// { id, result } or { id, failed }.
import { nameService } from './name-tables.js';

const answerTo = nameService();

self.onmessage = ({ data }) => {
    try {
        postMessage({ id: data.id, result: answerTo(data) });
    } catch (error) {
        postMessage({ id: data.id, failed: String(error) });
    }
};
