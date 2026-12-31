package it.comune.trieste.ouf.onboarding.application;

import java.util.*;
import java.util.regex.*;

/** Flat Turtle statements from the signed-off CSV manifest. No URI resolution or inference.
 * Skip unsupported statements, never search inside literals, comments or blank-node structures. */
final class CsvPublishedLabels {
  private static final String RDF="http://www.w3.org/1999/02/22-rdf-syntax-ns#";
  private static final String RDFS="http://www.w3.org/2000/01/rdf-schema#";
  private static final String OWL="http://www.w3.org/2002/07/owl#";
  private static final String PREF="http://www.w3.org/2004/02/skos/core#prefLabel";
  private static final Pattern TOKEN=Pattern.compile(
      "\\s++|#[^\\r\\n]*+|<[^<>\\s\\\\]*+>|[.,;\\[\\]()]|"
      +"\"(?:[^\"\\\\]++|\\\\.)*+\"|'(?:[^'\\\\]++|\\\\.)*+'|"
      +"[^\\s<>\"'#,;.\\[\\]()]++(?:\\.[^\\s<>\"'#,;.\\[\\]()]++)*+");
  private final Map<String,String> prefixes=new HashMap<>();
  private final Set<String> typed=new HashSet<>();
  private final Map<String,Set<String>> labels=new HashMap<>();

  static Set<String> read(String turtle) {
    var graph=new CsvPublishedLabels();
    var tokens=TOKEN.matcher(turtle);
    var line=new ArrayList<String>();
    int depth=0;
    for(int pos=0;pos<turtle.length();) {
      if(turtle.startsWith("\"\"\"",pos) || turtle.startsWith("'''",pos)) {
        String quote=turtle.substring(pos,pos+3);
        pos+=3;
        while(pos<turtle.length() && !turtle.startsWith(quote,pos))
          pos+=turtle.charAt(pos)=='\\'?2:1;
        if(pos>=turtle.length()) return Set.of();
        pos+=3;
        line.add("");
        continue;
      }
      if(!tokens.region(pos,turtle.length()).lookingAt()) return Set.of();
      pos=tokens.end();
      String token=tokens.group();
      if(token.isBlank() || token.startsWith("#")) continue;
      if(token.equals("[") || token.equals("(")) depth++;
      if(token.equals("]") || token.equals(")")) depth--;
      if(depth<0) return Set.of();
      if(depth==0 && token.equals(".")) {
        graph.statement(line);
        line.clear();
      } else {
        line.add(token);
        if(line.size()==3 && "PREFIX".equalsIgnoreCase(line.getFirst())) {
          graph.statement(line);
          line.clear();
        }
      }
    }
    var result=new TreeSet<String>();
    for(var subject:graph.typed) result.addAll(graph.labels.getOrDefault(subject,Set.of()));
    return result;
  }

  private String iri(String token) {
    if(token.startsWith("<") && token.contains(":")) return token.substring(1,token.length()-1);
    int cut=token.indexOf(':');
    if(cut<0) return "";
    var base=prefixes.get(token.substring(0,cut+1));
    return base==null?"":base+token.substring(cut+1);
  }

  private void statement(List<String> tokens) {
    if(tokens.size()<3) return;
    var first=tokens.getFirst();
    if(first.equals("@prefix") || first.equalsIgnoreCase("PREFIX")) {
      if(tokens.size()==3 && tokens.get(1).endsWith(":") && tokens.get(2).startsWith("<"))
        prefixes.put(tokens.get(1),iri(tokens.get(2)));
      return;
    }
    String subject=iri(first);
    if(subject.isEmpty()) return;
    String predicate="";
    for(int i=1;i<tokens.size();) {
      if(tokens.get(i).equals(";")) { i++; predicate=""; continue; }
      if(predicate.isEmpty()) {
        String key=tokens.get(i++);
        predicate=key.equals("a")?RDF+"type":iri(key);
      }
      int start=i;
      while(i<tokens.size() && !tokens.get(i).equals(";") && !tokens.get(i).equals(",")) {
        if(tokens.get(i).equals("[") || tokens.get(i).equals("(")) return;
        i++;
      }
      if(i==start) return;
      String value=tokens.get(start);
      if(predicate.equals(RDF+"type") && i==start+1) {
        switch(iri(value)) {
          case OWL+"Class",RDFS+"Class",OWL+"ObjectProperty",OWL+"DatatypeProperty",RDF+"Property" -> typed.add(subject);
        }
      } else if((predicate.equals(RDFS+"label") || predicate.equals(PREF)) && i==start+2
          && (value.startsWith("\"") || value.startsWith("'")) && value.length()<=66
          && tokens.get(start+1).matches("(?i)@(it|en)(?:-[a-z]{2})?")) {
        labels.computeIfAbsent(subject,k->new HashSet<>()).add(value.substring(1,value.length()-1));
      }
      if(i<tokens.size() && tokens.get(i).equals(",")) i++;
    }
  }
}
