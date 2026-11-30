const ActivityVault=(()=>{
const enc=new TextEncoder(),dec=new TextDecoder("utf-8",{fatal:true});
const aad=enc.encode("activity-vault-v1");
const hex=b=>Array.from(b,x=>x.toString(16).padStart(2,"0")).join("");
function bytes(s,n){if(typeof s!=="string"||s.length%2||!/^[a-f0-9]+$/.test(s)||(n!==undefined&&s.length!==2*n))throw Error("Invalid encrypted file");return Uint8Array.from(s.match(/../g),x=>parseInt(x,16));}
async function key(password,salt){if(typeof password!=="string"||password.length<12)throw Error("Χρειάζεται συνθηματικό τουλάχιστον 12 χαρακτήρων.");const base=await crypto.subtle.importKey("raw",enc.encode(password),"PBKDF2",false,["deriveKey"]);return crypto.subtle.deriveKey({name:"PBKDF2",hash:"SHA-256",salt,iterations:600000},base,{name:"AES-GCM",length:256},false,["encrypt","decrypt"]);}
async function seal(text,password){const salt=crypto.getRandomValues(new Uint8Array(16)),iv=crypto.getRandomValues(new Uint8Array(12));const k=await key(password,salt);const cipher=await crypto.subtle.encrypt({name:"AES-GCM",iv,additionalData:aad},k,enc.encode(text));return JSON.stringify({format:"activity-vault-v1",salt:hex(salt),iv:hex(iv),ciphertext:hex(new Uint8Array(cipher))});}
async function open(text,password){const o=JSON.parse(text);if(!o||o.format!=="activity-vault-v1"||typeof o.ciphertext!=="string"||o.ciphertext.length>40*1024*1024)throw Error("Invalid encrypted file");const salt=bytes(o.salt,16),iv=bytes(o.iv,12),cipher=bytes(o.ciphertext);if(cipher.length<16)throw Error("Invalid encrypted file");const k=await key(password,salt);return dec.decode(await crypto.subtle.decrypt({name:"AES-GCM",iv,additionalData:aad},k,cipher));}
return {seal,open};
})();
if(typeof module!=="undefined")module.exports=ActivityVault;
