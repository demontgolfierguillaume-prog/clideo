const { contextBridge, ipcRenderer } = require('electron');

const calls = ['browse', 'viewport', 'search', 'choices', 'download', 'season', 'jobs', 'library', 'playback'];
const events = ['browser', 'media', 'jobs', 'batch'];
const api = Object.fromEntries(calls.map(name => [name, (...args) => ipcRenderer.invoke(`clideo:${name}`, ...args)]));
api.on = (name, callback) => {
  if (events.includes(name)) ipcRenderer.on(`clideo:${name}`, (_event, data) => callback(data));
};
contextBridge.exposeInMainWorld('clideo', api);
