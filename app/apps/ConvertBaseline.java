/* Copyright 2017-2018 Fabian Steeg, hbz. Licensed under the EPL 2.0 */

package apps;

import static apps.Convert.config;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.Reader;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import org.elasticsearch.common.geo.GeoPoint;
import org.metafacture.elasticsearch.JsonToElasticsearchBulk;
import org.metafacture.flowcontrol.ObjectExceptionCatcher;
import org.metafacture.io.FileOpener;
import org.metafacture.io.ObjectWriter;
import org.metafacture.xml.XmlDecoder;
import org.metafacture.xml.XmlElementSplitter;

import apps.Convert.ToAuthorityJson;

public class ConvertBaseline {

	public static void main(String[] args) {
		if (args.length == 3 || args.length == 0) {
			File inFile = new File(args.length == 3 ? args[0] : config("data.rdfxml"));
			List<String> input = inFile.isDirectory()
					? Arrays.asList(inFile.listFiles()).stream().map(File::getAbsolutePath).collect(Collectors.toList())
					: Arrays.asList(inFile.getAbsolutePath());
			File outFile = new File(args.length == 3 ? args[1] : config("data.jsonlines"));
			File deprecatedFile = new File(args.length == 3 ? args[2] : config("index.delete.baseline"));
			deprecatedFile.delete();
			Set<String> deprecated = new CopyOnWriteArraySet<>();
			Map<String, GeoPoint> geo = Convert.loadGeoLookup();
			List<Exception> failures = new CopyOnWriteArrayList<>();
			CountDownLatch latch = new CountDownLatch(input.size());
			ExecutorService pool = Executors.newFixedThreadPool(input.size());
			try {
				for (String file : input) {
					pool.execute(() -> {
						try {
							processFile(file, outFile, deprecated, geo);
						} catch (Exception e) {
							failures.add(e);
							e.printStackTrace();
						} finally {
							latch.countDown();
						}
					});
				}
				latch.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				pool.shutdown();
			}
			if (!failures.isEmpty()) {
				System.err.println(failures.size() + " file(s) failed to be processed, see stack traces above.");
			}
			try (PrintWriter pw = new PrintWriter(new FileOutputStream(deprecatedFile, true))) {
				deprecated.forEach(id -> pw.println(id));
			} catch (FileNotFoundException e) {
				e.printStackTrace();
			}
		} else {
			System.err.println(
					"Pass either three arguments, the input (file or directory), the output file, and the file to store deprecated IDs,"
							+ "or none, for input, output, and deprecated locations specified in application.conf");
		}
	}

	private static void processFile(String file, File outFile, Set<String> deprecated,
			Map<String, GeoPoint> geo) {
		FileOpener opener = new FileOpener();
		File out = outFile.isDirectory() ? new File(outFile, new File(file).getName() + ".jsonl") : outFile;
		XmlElementSplitter splitter = new XmlElementSplitter();
		splitter.setElementName("Description");
		splitter.setTopLevelElement("rdf:RDF");
		ToAuthorityJson encodeJson = new ToAuthorityJson(deprecated, geo);
		JsonToElasticsearchBulk bulk = new JsonToElasticsearchBulk("id", config("index.type"),
				config("index.prod.name"));
		ObjectWriter<String> writer = new ObjectWriter<>(out.getAbsolutePath());
		ObjectExceptionCatcher<Reader> exceptionCatcher = new ObjectExceptionCatcher<>();
		exceptionCatcher.setLogStackTrace(true);
		try {
			opener//
					.setReceiver(exceptionCatcher)//
					.setReceiver(new XmlDecoder())//
					.setReceiver(splitter)//
					.setReceiver(encodeJson)//
					.setReceiver(bulk)//
					.setReceiver(writer);
			opener.process(file);
		} finally {
			opener.closeStream();
			writer.closeStream();
		}
	}
}
